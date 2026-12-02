package com.tessura.mobile.engine

import java.io.File

enum class DownloadStatus {
    /** Waiting for a free slot in its queue, or for the queue's schedule, Wi-Fi or charger. */
    QUEUED,
    /** Just added: the link has not answered yet, so name and size are still guesses. */
    PROBING,
    /** Reserving the file's full size on the phone. */
    ALLOCATING,
    DOWNLOADING,
    /** All bytes are here; working out the checksum the PC will ask for. */
    CHECKING,
    /** Stopped by the user. Stays stopped until they resume it. */
    PAUSED,
    STOPPED,
    LINK_EXPIRED,
    COMPLETED,
    FAILED
}

enum class TransferAction {
    NONE,
    COPY_TO_PC,
    CUT_TO_PC
}

enum class TransportMode {
    USB,
    LAN
}

/** What a file is, for the Folders filter. */
enum class FileKind(val label: String) {
    ARCHIVE("Games and archives"),
    VIDEO("Videos"),
    APP("Apps"),
    MUSIC("Music"),
    OTHER("Other files");

    companion object {
        private val video = setOf("mp4", "mkv", "avi", "mov", "webm", "m4v", "flv", "wmv", "ts")
        private val music = setOf("mp3", "flac", "wav", "m4a", "ogg", "opus", "aac")
        private val app = setOf("apk", "xapk", "apks", "exe", "msi")

        fun of(fileName: String): FileKind {
            if (ArchivePartDetector.parse(fileName) != null) return ARCHIVE
            return when (fileName.substringAfterLast('.', "").lowercase()) {
                in video -> VIDEO
                in music -> MUSIC
                in app -> APP
                else -> OTHER
            }
        }
    }
}

/**
 * A queue: how many of its downloads run at once and when it is allowed to run.
 * "main" always exists and is where a download goes unless the user picks another queue.
 */
data class QueueConfig(
    val id: String,
    val name: String,
    val maxAtOnce: Int = 2,
    /** New downloads in this queue go to the PC as soon as they finish. */
    val sendWhenDone: Boolean = true,
    val scheduled: Boolean = false,
    /** ISO days the schedule starts on: 1 = Monday .. 7 = Sunday. */
    val days: Set<Int> = setOf(1, 2, 3, 4, 5, 6, 7),
    /** Minutes after midnight. */
    val startMin: Int = 2 * 60 + 30,
    val stopMin: Int = 7 * 60 + 30,
    val wifiOnly: Boolean = false,
    val chargingOnly: Boolean = false
) {
    /** Is the schedule open at this moment? A window may run past midnight (22:00 to 06:00). */
    fun windowOpen(day: Int, minute: Int): Boolean {
        if (!scheduled) return true
        if (startMin == stopMin) return day in days
        if (startMin < stopMin) return day in days && minute >= startMin && minute < stopMin
        val yesterday = if (day == 1) 7 else day - 1
        return (day in days && minute >= startMin) || (yesterday in days && minute < stopMin)
    }

    companion object {
        const val MAIN_ID = "main"
        val Main = QueueConfig(id = MAIN_ID, name = "Main")
    }
}

/**
 * Byte-range segment state persisted for instant resume & dynamic segment splitting.
 */
data class DownloadSegment(
    val id: Int,
    val startOffset: Long,
    @Volatile var currentOffset: Long,
    @Volatile var endOffsetInclusive: Long
) {
    val remainingBytes: Long
        get() = (endOffsetInclusive - currentOffset + 1L).coerceAtLeast(0L)

    val completedBytes: Long
        get() = (currentOffset - startOffset).coerceAtLeast(0L)

    val isDone: Boolean
        get() = currentOffset > endOffsetInclusive
}

data class DownloadOptions(
    val parallelConnections: Int = 8,         // 1..16 concurrent byte-range streams
    val dynamicSegmentSplitting: Boolean = true,
    val speedLimitBytesPerSec: Long = 0L,     // 0 = unlimited
    val maxRetries: Int = 8,
    val baseRetryDelayMs: Long = 1500L,
    val customUserAgent: String = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36",
    val referer: String? = null,
    val cookieHeader: String? = null,
    val expectedChecksumSha256: String? = null,
    val wifiOnly: Boolean = false,
    /** Which queue decides when this download runs. */
    val queueId: String = QueueConfig.MAIN_ID
)

/**
 * What happens once a download (or every part of a game) is on the phone.
 * The phone's copy is deleted only for CUT, and only after the PC confirms it has everything.
 */
data class PcPostDownloadRule(
    /** Send to the PC by itself when the download finishes. */
    val selectedForPc: Boolean = true,
    val action: TransferAction = TransferAction.CUT_TO_PC,
    val autoExtractOnPc: Boolean = true,
    val archivePassword: String? = null,
    /** Which PC it goes to. null = whichever PC is the default at that moment. */
    val pcId: String? = null
)

data class DownloadTask(
    val taskId: String,
    @Volatile var url: String,
    val fileName: String,
    val targetFile: File,
    val totalBytes: Long,
    val supportsRanges: Boolean,
    val etag: String?,
    val lastModified: String?,
    val partDescriptor: ArchivePartDescriptor?,
    val options: DownloadOptions,
    @Volatile var status: DownloadStatus = DownloadStatus.QUEUED,
    @Volatile var downloadedBytes: Long = 0L,
    @Volatile var speedBytesPerSec: Long = 0L,
    @Volatile var sha256Hex: String? = null,
    @Volatile var errorMessage: String? = null,
    /** Empty until the link has answered: that is how a just-added download is told apart. */
    val segments: MutableList<DownloadSegment> = mutableListOf(),
    @Volatile var pcRule: PcPostDownloadRule = PcPostDownloadRule(),
    @Volatile var pcSyncStatus: String = "Idle"
)
