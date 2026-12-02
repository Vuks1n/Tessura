package com.tessura.mobile.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Tessura's download engine.
 *
 *  - Several HTTP Range connections per file, writing into one pre-sized file. A connection that
 *    finishes its range takes half of the largest range still running.
 *  - A link that expired (401/403/410) can be swapped for a fresh one and the download continues
 *    from the bytes it already has, after checking that the new link serves the same file.
 *  - A new download is listed the moment it is added. Asking the link for its name and size,
 *    reserving the space, downloading and checksumming are separate, visible steps.
 *  - Queues decide what runs: [pump] starts waiting downloads up to each queue's limit and puts
 *    running ones back in line when their queue is not allowed to run.
 */
class SegmentedDownloadEngine(
    private val downloadDir: File,
    private val store: DownloadStateStore,
    private val queues: () -> List<QueueConfig>,
    /** May this queue download right now (schedule, Wi-Fi, charger)? */
    private val mayRun: (QueueConfig) -> Boolean,
    private val onTasksUpdated: (List<DownloadTask>) -> Unit,
    /** Called once a download is complete and checksummed. */
    private val onTaskFinished: (DownloadTask) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tasks = LinkedHashMap<String, DownloadTask>()
    private val activeJobs = ConcurrentHashMap<String, Job>()
    /** The most recent job per download, so a restart waits for the old one to let go of the file. */
    private val lastJobs = ConcurrentHashMap<String, Job>()
    private val liveCalls = ConcurrentHashMap<String, MutableSet<Call>>()
    /** "taskId#segmentId" of ranges a connection is working on. */
    private val claimed: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val pumpLock = Any()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    init {
        downloadDir.mkdirs()
        for (saved in store.loadAllTasks()) {
            tasks[saved.taskId] = saved
        }
    }

    fun snapshotTasks(): List<DownloadTask> = synchronized(tasks) { tasks.values.toList() }

    private fun taskOf(taskId: String): DownloadTask? = synchronized(tasks) { tasks[taskId] }

    private fun replace(task: DownloadTask) {
        synchronized(tasks) { if (tasks.containsKey(task.taskId)) tasks[task.taskId] = task }
    }

    fun isRunning(taskId: String): Boolean = activeJobs.containsKey(taskId)

    /**
     * List a new download right away, under the name in its link. Nothing here touches the
     * network, so this is safe to call from the UI thread; the real name and size arrive once the
     * download gets its turn.
     */
    fun enqueueUrl(
        url: String,
        options: DownloadOptions = DownloadOptions(),
        pcRule: PcPostDownloadRule = PcPostDownloadRule()
    ): String {
        val taskId = UUID.randomUUID().toString()
        val name = cleanName(LinkParser.fileNameOf(url))
        val task = DownloadTask(
            taskId = taskId,
            url = url,
            fileName = name,
            targetFile = File(downloadDir, name),
            totalBytes = -1L,
            supportsRanges = false,
            etag = null,
            lastModified = null,
            partDescriptor = ArchivePartDetector.parse(name),
            options = options,
            status = DownloadStatus.PROBING,
            pcRule = pcRule
        )
        synchronized(tasks) { tasks[taskId] = task }
        publish()
        scope.launch {
            store.upsertTask(task)
            pump()
        }
        return taskId
    }

    /** Size of the file behind a link, or -1 when the link does not say. For the Add links sheet. */
    suspend fun sizeOf(url: String): Long = withContext(Dispatchers.IO) {
        runCatching { probeRemoteFile(url, DownloadOptions(), "probe").contentLength }.getOrDefault(-1L)
    }

    /**
     * Start what may start and hold back what may not. Call it whenever something changes that
     * could matter: a download was added or finished, a queue was edited, the clock reached a
     * schedule time, Wi-Fi or the charger came or went.
     */
    fun pump() {
        synchronized(pumpLock) {
            val known = queues()
            val all = snapshotTasks()
            for (queue in known) {
                val mine = all.filter { queueIdOf(it, known) == queue.id }
                val running = mine.filter { activeJobs.containsKey(it.taskId) }
                if (!mayRun(queue)) {
                    running.forEach { stopJob(it.taskId, DownloadStatus.QUEUED) }
                    continue
                }
                var free = queue.maxAtOnce.coerceIn(1, 8) - running.size
                for (task in mine) {
                    if (free <= 0) break
                    if (activeJobs.containsKey(task.taskId)) continue
                    if (task.status == DownloadStatus.QUEUED || task.status == DownloadStatus.PROBING) {
                        start(task.taskId)
                        free--
                    }
                }
            }
        }
        publish()
    }

    /** A download whose queue was deleted falls back to the main queue. */
    private fun queueIdOf(task: DownloadTask, known: List<QueueConfig>): String =
        if (known.any { it.id == task.options.queueId }) task.options.queueId else QueueConfig.MAIN_ID

    private fun start(taskId: String) {
        if (activeJobs.containsKey(taskId)) return
        val previous = lastJobs[taskId]
        val job = scope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            taskOf(taskId)?.let { runTask(it) }
        }
        activeJobs[taskId] = job
        lastJobs[taskId] = job
        job.invokeOnCompletion {
            activeJobs.remove(taskId, job)
            lastJobs.remove(taskId, job)
            scope.launch { pump() } // a slot is free: let the next one in
        }
        job.start()
    }

    private fun stopJob(taskId: String, to: DownloadStatus) {
        activeJobs.remove(taskId)?.cancel()
        liveCalls.remove(taskId)?.forEach { it.cancel() }
        val task = taskOf(taskId) ?: return
        if (task.status != DownloadStatus.COMPLETED) {
            task.status = to
            task.speedBytesPerSec = 0L
            store.upsertTask(task)
        }
    }

    /** Stop until the user says otherwise. Bytes already here are kept. */
    fun pause(taskId: String) {
        stopJob(taskId, DownloadStatus.PAUSED)
        publish()
    }

    /** Put a paused, failed or expired download back in line. It starts when its queue has room. */
    fun resume(taskId: String) {
        val task = taskOf(taskId) ?: return
        if (task.status == DownloadStatus.COMPLETED || activeJobs.containsKey(taskId)) return
        task.errorMessage = null
        task.status = if (task.segments.isEmpty()) DownloadStatus.PROBING else DownloadStatus.QUEUED
        store.upsertTask(task)
        pump()
    }

    /**
     * The same file behind a new link: check that the size matches and that 4 KB already on the
     * phone equals what the new link serves, then continue from where the download stopped.
     */
    fun refreshDownloadLinkAndResume(taskId: String, newUrl: String, onError: (String) -> Unit = {}) {
        scope.launch {
            val task = taskOf(taskId) ?: return@launch
            stopJob(taskId, DownloadStatus.PAUSED)
            try {
                if (task.segments.isNotEmpty()) {
                    val probe = probeRemoteFile(newUrl, task.options, taskId)
                    if (task.totalBytes > 0 && probe.contentLength > 0 && probe.contentLength != task.totalBytes) {
                        onError("That link is a different file: its size does not match what is already here.")
                        return@launch
                    }
                    if (task.downloadedBytes > 0 && !probe.acceptsRanges) {
                        onError("That link cannot continue a download. Use one from the same site as before.")
                        return@launch
                    }
                    if (task.downloadedBytes >= 4096L && task.targetFile.exists()) {
                        val verifyStart = synchronized(task.segments) {
                            task.segments.firstOrNull { it.completedBytes >= 4096L }?.startOffset ?: 0L
                        }
                        if (!verifyOverlapWindow(newUrl, task.options, task.targetFile, verifyStart, 4096)) {
                            onError("That link serves different bytes than the part already downloaded.")
                            return@launch
                        }
                    }
                }
                task.url = newUrl
                task.errorMessage = null
                store.upsertTask(task)
                resume(taskId)
            } catch (e: Exception) {
                onError("Could not check the new link: ${e.message}")
            }
        }
    }

    /**
     * Take downloads off the list.
     * @param deleteLocalFile also delete what was downloaded from the phone.
     */
    fun removeOrDeleteTasks(taskIds: Collection<String>, deleteLocalFile: Boolean) {
        for (id in taskIds.toList()) {
            activeJobs.remove(id)?.cancel()
            liveCalls.remove(id)?.forEach { it.cancel() }
            val removed = synchronized(tasks) { tasks.remove(id) }
            store.deleteTask(id)
            if (deleteLocalFile && removed != null && removed.targetFile.exists()) {
                runCatching { removed.targetFile.delete() }
            }
        }
        publish()
    }

    fun updatePcRuleForTasks(taskIds: Collection<String>, rule: (PcPostDownloadRule) -> PcPostDownloadRule) {
        synchronized(tasks) {
            for (id in taskIds) {
                tasks[id]?.let { t ->
                    t.pcRule = rule(t.pcRule)
                    store.upsertTask(t)
                }
            }
        }
        publish()
    }

    /** Move downloads to another queue. Running ones go back in line and follow the new queue's rules. */
    fun setQueue(taskIds: Collection<String>, queueId: String) {
        for (id in taskIds) {
            val task = taskOf(id) ?: continue
            if (task.options.queueId == queueId) continue
            val wasLive = activeJobs.containsKey(id)
            if (wasLive) stopJob(id, DownloadStatus.QUEUED)
            val moved = task.copy(options = task.options.copy(queueId = queueId))
            replace(moved)
            store.upsertTask(moved)
        }
        pump()
    }

    // ------------------------------------------------------------------ one download, start to finish

    /** Checks for cancellation first, so a paused download never flips back to a running state. */
    private suspend fun phase(task: DownloadTask, status: DownloadStatus) {
        currentCoroutineContext().ensureActive()
        task.status = status
        task.errorMessage = null
        publish()
    }

    private suspend fun runTask(initial: DownloadTask) {
        var task = initial
        try {
            if (task.segments.isEmpty()) task = probeInto(task)

            val needsRoom = task.totalBytes > 0 && (!task.targetFile.exists() || task.targetFile.length() != task.totalBytes)
            if (needsRoom) {
                phase(task, DownloadStatus.ALLOCATING)
                task.targetFile.parentFile?.mkdirs()
                val missing = task.totalBytes - (if (task.targetFile.exists()) task.targetFile.length() else 0L)
                val free = (task.targetFile.parentFile ?: downloadDir).usableSpace
                if (free in 1 until missing) {
                    throw IOException("Not enough room on this phone: it needs ${missing / 1_048_576} MB more, ${free / 1_048_576} MB is free.")
                }
                RandomAccessFile(task.targetFile, "rw").use { raf -> raf.setLength(task.totalBytes) }
            }

            phase(task, DownloadStatus.DOWNLOADING)
            val rateLimiter = BandwidthLimiter(task.options.speedLimitBytesPerSec)
            val running = task
            val progressTicker = scope.launch {
                var lastBytes = computeDownloadedBytes(running)
                var lastTime = System.currentTimeMillis()
                var ticks = 0
                while (isActive && running.status == DownloadStatus.DOWNLOADING) {
                    delay(600)
                    val nowBytes = computeDownloadedBytes(running)
                    val nowTime = System.currentTimeMillis()
                    val dtSec = ((nowTime - lastTime).coerceAtLeast(1L)) / 1000.0
                    running.downloadedBytes = nowBytes
                    running.speedBytesPerSec = ((nowBytes - lastBytes) / dtSec).toLong().coerceAtLeast(0L)
                    lastBytes = nowBytes
                    lastTime = nowTime
                    // Saving every tick would hammer the database; every few seconds is plenty for resume.
                    if (++ticks % 5 == 0) store.upsertTask(running)
                    publish()
                }
            }
            try {
                if (!task.supportsRanges || task.totalBytes <= 0L) {
                    downloadSingleStream(task, rateLimiter)
                } else {
                    downloadMultiSegmented(task, rateLimiter)
                }
            } finally {
                progressTicker.cancel()
            }

            phase(task, DownloadStatus.CHECKING)
            task.downloadedBytes = task.targetFile.length()
            task.speedBytesPerSec = 0L
            store.upsertTask(task)
            val sha = computeFileSha256(task.targetFile)
            task.sha256Hex = sha
            val expected = task.options.expectedChecksumSha256?.trim()?.lowercase()
            if (!expected.isNullOrEmpty() && expected != sha.lowercase()) {
                throw IOException("The file does not match its checksum.")
            }

            currentCoroutineContext().ensureActive()
            task.status = DownloadStatus.COMPLETED
            store.upsertTask(task)
            publish()
            onTaskFinished(task)
        } catch (ce: CancellationException) {
            throw ce
        } catch (le: LinkExpiredException) {
            currentCoroutineContext().ensureActive()
            task.status = DownloadStatus.LINK_EXPIRED
            task.speedBytesPerSec = 0L
            task.errorMessage = "The link expired."
            store.upsertTask(task)
            publish()
        } catch (e: Exception) {
            // A paused download's sockets are closed under it; that is not a failure.
            currentCoroutineContext().ensureActive()
            task.status = DownloadStatus.FAILED
            task.speedBytesPerSec = 0L
            task.errorMessage = e.message ?: "The download stopped."
            store.upsertTask(task)
            publish()
        }
    }

    /** Ask the link for the real name and size, and turn the placeholder into a full download. */
    private suspend fun probeInto(task: DownloadTask): DownloadTask {
        phase(task, DownloadStatus.PROBING)
        val probe = probeRemoteFile(task.url, task.options, task.taskId)
        val file = uniqueTarget(cleanName(probe.fileName), task.taskId)
        val ready = task.copy(
            fileName = file.name,
            targetFile = file,
            totalBytes = probe.contentLength,
            supportsRanges = probe.acceptsRanges,
            etag = probe.etag,
            lastModified = probe.lastModified,
            partDescriptor = ArchivePartDetector.parse(file.name),
            segments = buildInitialSegments(probe.contentLength, probe.acceptsRanges, task.options.parallelConnections).toMutableList()
        )
        currentCoroutineContext().ensureActive()
        replace(ready)
        store.upsertTask(ready)
        publish()
        return ready
    }

    /** A free file name in the download folder: "name (2).ext" when "name.ext" is taken. */
    private fun uniqueTarget(name: String, ownId: String): File {
        val taken = synchronized(tasks) { tasks.values.filter { it.taskId != ownId }.map { it.targetFile.absolutePath }.toSet() }
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
        var candidate = File(downloadDir, name)
        var n = 2
        while (candidate.exists() || candidate.absolutePath in taken) {
            candidate = File(downloadDir, "$base ($n)$ext")
            n++
        }
        return candidate
    }

    private suspend fun downloadMultiSegmented(task: DownloadTask, limiter: BandwidthLimiter) = coroutineScope {
        val workerCount = task.options.parallelConnections.coerceIn(1, 16)
        val workers = (0 until workerCount).map {
            async {
                while (isActive) {
                    val seg = claimOrSplitSegment(task) ?: break
                    downloadSegmentWithRetry(task, seg, limiter)
                }
            }
        }
        workers.awaitAll()
    }

    /** Take a range nobody is working on, or split the largest one still running (2 MB or more left). */
    private fun claimOrSplitSegment(task: DownloadTask): DownloadSegment? {
        synchronized(task.segments) {
            val free = task.segments.firstOrNull { !it.isDone && !claimed.contains(claimKey(task, it)) }
            if (free != null) {
                claimed.add(claimKey(task, free))
                return free
            }
            if (!task.options.dynamicSegmentSplitting) return null

            val largest = task.segments.filter { !it.isDone }.maxByOrNull { it.remainingBytes } ?: return null
            if (largest.remainingBytes < 2L * 1024L * 1024L) return null

            val mid = largest.currentOffset + (largest.remainingBytes / 2L)
            val oldEnd = largest.endOffsetInclusive
            largest.endOffsetInclusive = mid - 1L

            val nextId = (task.segments.maxOfOrNull { it.id } ?: 0) + 1
            val splitSeg = DownloadSegment(id = nextId, startOffset = mid, currentOffset = mid, endOffsetInclusive = oldEnd)
            task.segments.add(splitSeg)
            claimed.add(claimKey(task, splitSeg))
            return splitSeg
        }
    }

    private fun claimKey(task: DownloadTask, seg: DownloadSegment): String = "${task.taskId}#${seg.id}"

    private suspend fun downloadSegmentWithRetry(task: DownloadTask, seg: DownloadSegment, limiter: BandwidthLimiter) {
        var attempt = 0
        try {
            while (!seg.isDone) {
                currentCoroutineContext().ensureActive()
                try {
                    streamRangeIntoFile(task, seg, limiter)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (le: LinkExpiredException) {
                    throw le
                } catch (ioe: IOException) {
                    currentCoroutineContext().ensureActive()
                    attempt++
                    if (attempt > task.options.maxRetries) throw ioe
                    delay(task.options.baseRetryDelayMs * (1L shl min(attempt - 1, 4)))
                }
            }
        } finally {
            claimed.remove(claimKey(task, seg))
        }
    }

    /** Run a request that pause and remove can abort mid-transfer. */
    private inline fun <T> call(taskId: String, request: Request, block: (Response) -> T): T {
        val call = httpClient.newCall(request)
        val mine = liveCalls.getOrPut(taskId) { ConcurrentHashMap.newKeySet() }
        mine.add(call)
        try {
            return call.execute().use(block)
        } finally {
            mine.remove(call)
        }
    }

    private fun requestFor(url: String, options: DownloadOptions): Request.Builder {
        val builder = Request.Builder().url(url).header("User-Agent", options.customUserAgent)
        options.referer?.let { builder.header("Referer", it) }
        options.cookieHeader?.let { builder.header("Cookie", it) }
        return builder
    }

    private suspend fun streamRangeIntoFile(task: DownloadTask, seg: DownloadSegment, limiter: BandwidthLimiter) {
        val start = seg.currentOffset
        val end = seg.endOffsetInclusive
        if (start > end) return

        val request = requestFor(task.url, task.options).header("Range", "bytes=$start-$end").build()
        call(task.taskId, request) { resp ->
            if (resp.code == 401 || resp.code == 403 || resp.code == 410) throw LinkExpiredException(resp.code)
            if (resp.code != 206 && resp.code != 200) throw IOException("The server answered HTTP ${resp.code}.")
            val body = resp.body ?: throw IOException("The server sent nothing.")
            RandomAccessFile(task.targetFile, "rw").use { raf ->
                raf.seek(seg.currentOffset)
                val buf = ByteArray(64 * 1024)
                val stream = body.byteStream()
                while (seg.currentOffset <= seg.endOffsetInclusive) {
                    currentCoroutineContext().ensureActive() // this is what makes pause take effect at once
                    val maxAllowed = (seg.endOffsetInclusive - seg.currentOffset + 1L).coerceAtMost(buf.size.toLong()).toInt()
                    if (maxAllowed <= 0) break
                    val read = stream.read(buf, 0, maxAllowed)
                    if (read == -1) break
                    limiter.acquire(read)
                    raf.write(buf, 0, read)
                    seg.currentOffset += read
                }
            }
        }
    }

    private suspend fun downloadSingleStream(task: DownloadTask, limiter: BandwidthLimiter) {
        task.downloadedBytes = 0L
        call(task.taskId, requestFor(task.url, task.options).build()) { resp ->
            if (resp.code == 401 || resp.code == 403 || resp.code == 410) throw LinkExpiredException(resp.code)
            if (!resp.isSuccessful) throw IOException("The server answered HTTP ${resp.code}.")
            val body = resp.body ?: throw IOException("The server sent nothing.")
            task.targetFile.parentFile?.mkdirs()
            task.targetFile.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                val stream = body.byteStream()
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = stream.read(buf)
                    if (read == -1) break
                    limiter.acquire(read)
                    out.write(buf, 0, read)
                    task.downloadedBytes += read
                }
            }
        }
    }

    private fun verifyOverlapWindow(newUrl: String, options: DownloadOptions, file: File, offset: Long, length: Int): Boolean {
        val end = offset + length - 1
        val request = requestFor(newUrl, options).header("Range", "bytes=$offset-$end").build()
        httpClient.newCall(request).execute().use { resp ->
            if (resp.code != 206) return false
            val remoteBytes = resp.body?.bytes() ?: return false
            if (remoteBytes.size != length) return false
            val localBytes = ByteArray(length)
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(offset)
                raf.readFully(localBytes)
            }
            return remoteBytes.contentEquals(localBytes)
        }
    }

    private fun probeRemoteFile(url: String, options: DownloadOptions, taskId: String): RemoteProbeResult {
        val request = requestFor(url, options).header("Range", "bytes=0-0").build()
        return call(taskId, request) { resp ->
            if (resp.code == 401 || resp.code == 403 || resp.code == 410) throw LinkExpiredException(resp.code)
            if (!resp.isSuccessful && resp.code != 206) throw IOException("The link did not answer (HTTP ${resp.code}).")
            val contentRange = resp.header("Content-Range") // e.g. "bytes 0-0/1073741824"
            val totalFromRange = contentRange?.substringAfterLast('/')?.toLongOrNull()
            val totalLen = totalFromRange ?: resp.header("Content-Length")?.toLongOrNull() ?: -1L
            val acceptsRanges = resp.code == 206 || resp.header("Accept-Ranges")?.equals("bytes", true) == true
            RemoteProbeResult(
                fileName = extractFileName(resp.header("Content-Disposition"), resp.request.url.encodedPath),
                contentLength = totalLen,
                acceptsRanges = acceptsRanges && totalLen > 0,
                etag = resp.header("ETag"),
                lastModified = resp.header("Last-Modified")
            )
        }
    }

    private fun buildInitialSegments(totalBytes: Long, supportsRanges: Boolean, parallelConnections: Int): List<DownloadSegment> {
        if (!supportsRanges || totalBytes <= 0L) {
            return listOf(DownloadSegment(0, 0L, 0L, (totalBytes - 1L).coerceAtLeast(0L)))
        }
        val count = parallelConnections.coerceIn(1, 16)
        val chunk = totalBytes / count
        if (chunk < 256 * 1024) {
            return listOf(DownloadSegment(0, 0L, 0L, totalBytes - 1L))
        }
        return (0 until count).map { idx ->
            val start = idx * chunk
            val end = if (idx == count - 1) totalBytes - 1L else ((idx + 1) * chunk - 1L)
            DownloadSegment(idx, start, start, end)
        }
    }

    private fun computeDownloadedBytes(task: DownloadTask): Long =
        if (!task.supportsRanges || task.totalBytes <= 0L) {
            task.downloadedBytes
        } else {
            synchronized(task.segments) { task.segments.sumOf { it.completedBytes } }
        }

    private fun publish() {
        onTasksUpdated(snapshotTasks())
    }

    companion object {
        fun computeFileSha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered(256 * 1024).use { ins ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val r = ins.read(buf)
                    if (r <= 0) break
                    md.update(buf, 0, r)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        /** A name that is safe as a file on the phone and on Windows. */
        fun cleanName(raw: String): String {
            val cleaned = raw.map { c -> if (c < ' ' || c in "\\/:*?\"<>|") '_' else c }.joinToString("").trim().trim('.')
            return cleaned.take(180).ifEmpty { "download.bin" }
        }

        private fun extractFileName(contentDisposition: String?, urlPath: String): String {
            if (!contentDisposition.isNullOrBlank()) {
                val utf8Match = Regex("""filename\*=UTF-8''([^;\r\n]+)""", RegexOption.IGNORE_CASE).find(contentDisposition)
                if (utf8Match != null) {
                    return runCatching { URLDecoder.decode(utf8Match.groupValues[1], "UTF-8") }.getOrDefault(utf8Match.groupValues[1])
                }
                val stdMatch = Regex("""filename="?([^";\r\n]+)"?""", RegexOption.IGNORE_CASE).find(contentDisposition)
                if (stdMatch != null) {
                    return stdMatch.groupValues[1].trim()
                }
            }
            val seg = urlPath.substringAfterLast('/').takeIf { it.isNotBlank() } ?: "download.bin"
            return runCatching { URLDecoder.decode(seg, "UTF-8") }.getOrDefault(seg)
        }
    }
}

private data class RemoteProbeResult(
    val fileName: String,
    val contentLength: Long,
    val acceptsRanges: Boolean,
    val etag: String?,
    val lastModified: String?
)

private class LinkExpiredException(val httpCode: Int) : IOException("The link expired (HTTP $httpCode).")

private class BandwidthLimiter(private val bytesPerSec: Long) {
    private var nextAllowedNano = System.nanoTime()

    suspend fun acquire(bytes: Int) {
        if (bytesPerSec <= 0L || bytes <= 0) return
        val waitMs: Long
        synchronized(this) {
            val now = System.nanoTime()
            val durationNano = (bytes.toDouble() / bytesPerSec.toDouble() * 1_000_000_000.0).toLong()
            val target = maxOf(now, nextAllowedNano)
            nextAllowedNano = target + durationNano
            waitMs = ((target - now) / 1_000_000L).coerceAtLeast(0L)
        }
        if (waitMs > 2L) {
            delay(waitMs)
        }
    }
}
