package com.tessura.mobile.core

import androidx.compose.runtime.Immutable
import com.tessura.mobile.data.NotifyKind
import com.tessura.mobile.engine.DownloadStatus
import com.tessura.mobile.engine.FileKind
import com.tessura.mobile.engine.QueueConfig
import com.tessura.mobile.transfer.PcPairingConfig

/** Where one download is on its way from a link to the PC. */
enum class Stage {
    // getting it onto the phone
    ADDING, MAKING_ROOM, WAITING, DOWNLOADING, CHECKING, PAUSED, LINK_EXPIRED, DOWNLOAD_FAILED,
    // it is here
    ON_PHONE,
    // getting it to the PC
    SEND_QUEUED, SENDING, SEND_PAUSED, PC_LOST, UNPACKING, PART_FAILED, NEEDS_PASSWORD, ERROR,
    // it is there
    ON_PC;

    val downloading: Boolean get() = this == ADDING || this == MAKING_ROOM || this == WAITING || this == DOWNLOADING || this == CHECKING
    val sending: Boolean get() = this == SEND_QUEUED || this == SENDING || this == PC_LOST || this == UNPACKING
    /** Something is still happening, or it is stuck and needs a look. Everything except "here" and "there". */
    val active: Boolean get() = this != ON_PHONE && this != ON_PC
}

@Immutable
data class PartUi(
    val id: String,
    val name: String,
    val number: Int,
    val total: Long,
    val downloaded: Long,
    val speed: Long,
    val status: DownloadStatus
)

/** A transfer to the PC in progress. */
@Immutable
data class SendUi(
    val stage: Stage,
    val verified: Set<String> = emptySet(),
    val corrupt: List<String> = emptyList(),
    val current: String? = null,
    val currentSent: Long = 0,
    val currentTotal: Long = 0,
    val speedBps: Long = 0,
    val detail: String = ""
)

/** One row in the list: a single file, or every part of one archive. */
@Immutable
data class ItemUi(
    val key: String,
    val name: String,
    /** Short type tag shown before the name: RAR, MP4, APK. */
    val ext: String,
    val kind: FileKind,
    val isArchive: Boolean,
    val parts: List<PartUi>,
    val stage: Stage,
    val send: SendUi?,
    val pcId: String,
    val pcName: String,
    val queueId: String,
    val queueName: String,
    val sendWhenDone: Boolean,
    val hasPassword: Boolean,
    /** Why it is waiting, or what went wrong. */
    val detail: String,
    /** The PC it reached, once it did. */
    val onPcName: String,
    val path: String
) {
    val totalBytes: Long get() = parts.sumOf { it.total }
    val downloadedBytes: Long get() = parts.sumOf { it.downloaded }
    val speed: Long get() = parts.sumOf { it.speed }
    val isSet: Boolean get() = parts.size > 1
    val fraction: Float get() = if (totalBytes <= 0) 0f else (downloadedBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
    val secondsLeft: Long get() = if (speed <= 0) -1 else (totalBytes - downloadedBytes).coerceAtLeast(0) / speed
}

@Immutable
data class PcUi(val config: PcPairingConfig, val online: Boolean)

@Immutable
data class QueueUi(
    val config: QueueConfig,
    /** Downloads in it that are not finished yet. */
    val waiting: Int,
    val open: Boolean,
    /** "Running", "Starts at 02:30", "Waiting for Wi-Fi"... */
    val note: String
)

/** A newer release found on GitHub: its version, and the link to get it. */
@Immutable
data class UpdateUi(val version: String, val url: String)

@Immutable
data class SettingsUi(
    val updateCheck: Boolean = true,
    val version: String = "",
    val connections: Int = 8,
    val speedLimitMb: Int = 0,
    val wifiOnly: Boolean = false,
    val move: Boolean = true,
    val autoExtract: Boolean = true,
    val sounds: Boolean = false,
    val notify: Map<NotifyKind, Boolean> = emptyMap(),
    val saveTo: String = "",
    val freeBytes: Long = 0
)

/** A short message at the bottom of the screen. [undo] offers to take back the last add. */
@Immutable
data class Snack(val id: Long, val text: String, val undo: Boolean = false)

@Immutable
data class AppState(
    val update: UpdateUi? = null,
    /** What the last look for an update found, in words. */
    val updateNote: String = "",
    val items: List<ItemUi> = emptyList(),
    val pcs: List<PcUi> = emptyList(),
    val defaultPcId: String = PcPairingConfig.USB_ID,
    val queues: List<QueueUi> = emptyList(),
    val settings: SettingsUi = SettingsUi(),
    val snack: Snack? = null,
    val speedNote: String = ""
)

/** One entry from the Add links sheet: a file, or all the parts of one archive, with its password. */
data class AddItem(val urls: List<String>, val password: String = "")

fun fmtBytes(n: Long): String {
    if (n < 1024) return "$n B"
    val units = listOf("KB", "MB", "GB", "TB")
    var v = n.toDouble()
    var i = -1
    while (v >= 1024 && i < units.lastIndex) {
        v /= 1024
        i++
    }
    return if (v >= 100) "${v.toLong()} ${units[i]}" else "${String.format(java.util.Locale.US, "%.1f", v)} ${units[i]}"
}

fun fmtDuration(seconds: Long): String = when {
    seconds < 60 -> "${seconds.coerceAtLeast(1)} s"
    seconds < 3600 -> "${(seconds + 30) / 60} min"
    else -> "${String.format(java.util.Locale.US, "%.1f", seconds / 3600.0)} h"
}

fun fmtClock(minutes: Int): String = String.format(java.util.Locale.US, "%02d:%02d", (minutes / 60) % 24, minutes % 60)

fun percent(done: Long, total: Long): Int = if (total <= 0) 0 else (done * 100 / total).toInt().coerceIn(0, 100)

/** Is [candidate] a later version than [current]? "2.10.1" beats "2.9"; a leading "v" is ignored. */
fun isNewer(candidate: String, current: String): Boolean {
    fun parse(v: String): List<Int> =
        v.trim().trimStart('v', 'V').substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
    val a = parse(candidate)
    val b = parse(current)
    for (i in 0 until maxOf(a.size, b.size)) {
        val x = a.getOrElse(i) { 0 }
        val y = b.getOrElse(i) { 0 }
        if (x != y) return x > y
    }
    return false
}
