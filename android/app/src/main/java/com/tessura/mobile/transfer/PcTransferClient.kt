package com.tessura.mobile.transfer

import com.tessura.mobile.engine.DownloadTask
import com.tessura.mobile.engine.SegmentedDownloadEngine
import com.tessura.mobile.engine.TransferAction
import com.tessura.mobile.engine.TransportMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.random.Random

data class PcPairingConfig(
    val host: String,
    val port: Int = 54820,
    val pcName: String = "TESSURA-PC",
    val token: String = "",
    val transport: TransportMode = TransportMode.USB
) {
    /** Stable id for the saved-PC list. There is one USB slot; Wi-Fi PCs are keyed by address. */
    val id: String
        get() = if (transport == TransportMode.USB) USB_ID else "$host:$port"

    val baseUrl: String
        get() = if (transport == TransportMode.USB) "http://127.0.0.1:$port" else "http://$host:$port"

    fun toJson(): JSONObject = JSONObject()
        .put("host", host).put("port", port).put("pc_name", pcName).put("token", token)

    companion object {
        const val USB_ID = "usb"
        val Usb = PcPairingConfig(host = "127.0.0.1", pcName = "USB cable", transport = TransportMode.USB)

        fun fromQrJson(rawJson: String): PcPairingConfig {
            val obj = JSONObject(rawJson)
            return PcPairingConfig(
                host = obj.getString("host"),
                port = obj.optInt("port", 54820),
                pcName = obj.optString("pc_name", "TESSURA-PC"),
                token = obj.optString("token", ""),
                transport = TransportMode.LAN
            )
        }
    }
}

data class EstimatedSpeedMeasurement(
    val transport: TransportMode,
    val megabytesPerSec: Double,
    val megabitsPerSec: Double,
    val elapsedMs: Double
)

data class BatchSyncOutcome(
    val batchId: String,
    /** EXTRACTED | COMPLETED | CORRUPT_PARTS | PASSWORD_REQUIRED | WRONG_PASSWORD | MISSING_PARTS | EXTRACTOR_MISSING | STOPPED | ERROR */
    val status: String,
    val corruptParts: List<String>,
    val canDeleteMobileSource: Boolean,
    val errorDetail: String,
    val verifiedParts: Set<String> = emptySet()
)

/** The PC is reachable but has no room for this game right now. Worth asking again later. */
class PcFullException(message: String) : IOException(message)

sealed interface SendEvent {
    data class Progress(val part: String, val sent: Long, val total: Long) : SendEvent
    data class Verified(val part: String) : SendEvent
    /** Every part is on the PC with a matching checksum: the moment the rocket launches. */
    data object AllSent : SendEvent
}

/**
 * Phone -> PC transfer client (protocol v1). One batch per game, keyed by a batch id the caller
 * keeps, so a dropped connection or an app restart continues the same batch instead of starting over.
 */
class PcTransferClient(private val deviceId: String = "", deviceName: String = "") {
    // Header values must be plain ASCII or OkHttp refuses the request.
    private val deviceName = deviceName.filter { it in ' '..'~' }.trim()

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(0, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()
    private val pingHttp = http.newBuilder().connectTimeout(2, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS).build()

    @Volatile
    private var activeCall: Call? = null

    /** Abort the upload in flight (pause / cancel). The PC keeps the bytes, so it can resume. */
    fun cancelActive() {
        activeCall?.cancel()
    }

    // A blank token must not be sent: over USB the PC accepts loopback only when the header is absent.
    private fun request(config: PcPairingConfig, path: String): Request.Builder =
        Request.Builder().url(config.baseUrl + path).apply {
            if (config.token.isNotEmpty()) header("X-Tessura-Token", config.token)
            // Tells the PC which phone this is (it shows the name and keeps phones apart).
            if (deviceId.isNotEmpty()) header("X-Tessura-Device-Id", deviceId)
            if (deviceName.isNotEmpty()) header("X-Tessura-Device", deviceName)
        }

    private fun exec(req: Request): Response {
        val call = http.newCall(req)
        activeCall = call
        return call.execute()
    }

    private fun enc(name: String): String = URLEncoder.encode(name, "UTF-8").replace("+", "%20")

    /** Is this PC reachable right now? Returns its name. */
    suspend fun checkPcStatus(config: PcPairingConfig): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            pingHttp.newCall(request(config, "/api/v1/status").get().build()).execute().use { resp ->
                if (resp.code == 401) throw IOException("This PC has a new pair key. Scan its code again.")
                if (!resp.isSuccessful) throw IOException("PC unreachable (HTTP ${resp.code})")
                JSONObject(resp.body?.string() ?: "{}").optString("pc_name", config.pcName)
            }
        }
    }

    /**
     * Trade the code from the QR for a key that belongs to this phone alone, so the PC can remove
     * one phone without affecting the others. An older PC without pairing keeps the shared code.
     */
    suspend fun pair(config: PcPairingConfig): PcPairingConfig = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("device_id", deviceId).put("device_name", deviceName)
            http.newCall(
                request(config, "/api/v1/pair").post(body.toString().toRequestBody("application/json".toMediaType())).build()
            ).execute().use { resp ->
                val key = if (resp.isSuccessful) JSONObject(resp.body?.string() ?: "{}").optString("device_key", "") else ""
                if (key.isEmpty()) config else config.copy(token = key)
            }
        }.getOrDefault(config)
    }

    suspend fun measureSendSpeed(config: PcPairingConfig, probeMegabytes: Int = 16): Result<EstimatedSpeedMeasurement> =
        withContext(Dispatchers.IO) {
            runCatching {
                val totalBytes = probeMegabytes.coerceIn(4, 64).toLong() * 1024L * 1024L
                val chunk = Random.Default.nextBytes(256 * 1024)
                val body = object : RequestBody() {
                    override fun contentType() = "application/octet-stream".toMediaType()
                    override fun contentLength(): Long = totalBytes
                    override fun writeTo(sink: BufferedSink) {
                        var sent = 0L
                        while (sent < totalBytes) {
                            val step = minOf(chunk.size.toLong(), totalBytes - sent).toInt()
                            sink.write(chunk, 0, step)
                            sent += step
                        }
                    }
                }
                http.newCall(request(config, "/api/v1/speedtest/upload").post(body).build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("Speed test failed (HTTP ${resp.code})")
                    val json = JSONObject(resp.body?.string() ?: "{}")
                    EstimatedSpeedMeasurement(
                        transport = config.transport,
                        megabytesPerSec = json.optDouble("megabytes_per_sec", 0.0),
                        megabitsPerSec = json.optDouble("megabits_per_sec", 0.0),
                        elapsedMs = json.optDouble("elapsed_ms", 0.0)
                    )
                }
            }
        }

    /**
     * Send one game's parts and wait for the PC's verdict. Safe to call again with the same
     * [batchId] after any failure: parts the PC already verified are skipped and a half-sent part
     * continues from the byte the PC has. Never deletes anything on the phone; the caller does
     * that only when the outcome says `canDeleteMobileSource`.
     */
    suspend fun sendBatch(
        config: PcPairingConfig,
        batchId: String,
        groupName: String,
        parts: List<DownloadTask>,
        action: TransferAction,
        autoExtract: Boolean,
        archivePassword: String?,
        deviceName: String,
        /** Not an archive: the PC just saves the files where the user can find them. */
        plainFiles: Boolean,
        onEvent: (SendEvent) -> Unit
    ): BatchSyncOutcome = withContext(Dispatchers.IO) {
        var state = fetchBatch(config, batchId)
        if (state == null) {
            createBatch(config, batchId, groupName, parts, action, autoExtract && !plainFiles, archivePassword, deviceName, plainFiles)
            state = fetchBatch(config, batchId) ?: throw IOException("The PC did not accept the transfer")
        }
        for (task in parts) {
            ensureActive()
            if (task.fileName in state.verifiedParts) {
                onEvent(SendEvent.Verified(task.fileName))
                continue
            }
            task.pcSyncStatus = "Sending"
            val progress = { sent: Long, total: Long -> onEvent(SendEvent.Progress(task.fileName, sent, total)) }
            var result = uploadPart(config, batchId, task.targetFile, task.fileName, shaOf(task), overwrite = false, progress)
            if (result.corruptParts.isNotEmpty()) {
                // Damaged in transit, or a stale file of the same name was on the PC: one clean overwrite.
                ensureActive()
                result = uploadPart(config, batchId, task.targetFile, task.fileName, shaOf(task), overwrite = true, progress)
                if (result.corruptParts.isNotEmpty()) return@withContext result
            }
            task.pcSyncStatus = "Verified"
            onEvent(SendEvent.Verified(task.fileName))
        }
        onEvent(SendEvent.AllSent)
        awaitBatchTerminalState(config, batchId)
    }

    /** Broken volume repair: delete it on the PC, send a fresh copy of only that part, extract again. */
    suspend fun resendParts(
        config: PcPairingConfig,
        batchId: String,
        badTasks: List<DownloadTask>,
        password: String?,
        onEvent: (SendEvent) -> Unit
    ): BatchSyncOutcome = withContext(Dispatchers.IO) {
        for (task in badTasks) {
            ensureActive()
            exec(request(config, "/api/v1/batches/$batchId/parts/${enc(task.fileName)}").delete().build()).close()
            val freshSha = SegmentedDownloadEngine.computeFileSha256(task.targetFile).also { task.sha256Hex = it }
            task.pcSyncStatus = "Resending"
            val r = uploadPart(config, batchId, task.targetFile, task.fileName, freshSha, overwrite = true) { sent, total ->
                onEvent(SendEvent.Progress(task.fileName, sent, total))
            }
            if (r.corruptParts.isNotEmpty()) return@withContext r
            onEvent(SendEvent.Verified(task.fileName))
        }
        onEvent(SendEvent.AllSent)
        val current = awaitBatchTerminalState(config, batchId)
        // Auto-extract restarts by itself when the last part verifies; nudge it only if it did not.
        if (current.status in setOf("EXTRACTED", "CORRUPT_PARTS", "COMPLETED")) current else extract(config, batchId, password)
    }

    /** Ask the PC to extract (again), optionally with a password typed on the phone. */
    suspend fun extract(config: PcPairingConfig, batchId: String, password: String?): BatchSyncOutcome =
        withContext(Dispatchers.IO) {
            val body = JSONObject().apply { if (!password.isNullOrEmpty()) put("password", password) }
            exec(
                request(config, "/api/v1/batches/$batchId/extract")
                    .post(body.toString().toRequestBody("application/json".toMediaType())).build()
            ).use { resp -> if (!resp.isSuccessful) throw IOException("The PC could not start extracting (HTTP ${resp.code})") }
            awaitBatchTerminalState(config, batchId)
        }

    /** Cancel + clean up: drop the batch on the PC, with what it already received. */
    suspend fun removeFromPc(config: PcPairingConfig, batchId: String, partNames: List<String>): Unit =
        withContext(Dispatchers.IO) {
            val cancelled = runCatching {
                http.newCall(request(config, "/api/v1/batches/$batchId").delete().build()).execute().use { it.isSuccessful }
            }.getOrDefault(false)
            if (cancelled) return@withContext
            // A PC from before batch cancel existed: remove the parts one by one instead.
            for (name in partNames) {
                runCatching {
                    http.newCall(request(config, "/api/v1/batches/$batchId/parts/${enc(name)}").delete().build()).execute().close()
                }
            }
        }

    private fun shaOf(task: DownloadTask): String =
        task.sha256Hex ?: SegmentedDownloadEngine.computeFileSha256(task.targetFile).also { task.sha256Hex = it }

    private fun createBatch(
        config: PcPairingConfig,
        batchId: String,
        groupName: String,
        parts: List<DownloadTask>,
        action: TransferAction,
        autoExtract: Boolean,
        archivePassword: String?,
        deviceName: String,
        plainFiles: Boolean
    ) {
        val partsJson = JSONArray()
        parts.forEachIndexed { idx, task ->
            partsJson.put(
                JSONObject()
                    .put("part_name", task.fileName)
                    .put("part_index", task.partDescriptor?.partNumber ?: (idx + 1))
                    .put("size_bytes", task.targetFile.length())
                    .put("sha256", shaOf(task))
            )
        }
        val body = JSONObject()
            .put("batch_id", batchId)
            .put("group_name", groupName)
            .put("transfer_action", if (action == TransferAction.CUT_TO_PC) "CUT" else "COPY")
            .put("auto_extract", autoExtract)
            .put("archive_password", archivePassword ?: JSONObject.NULL)
            .put("transport", config.transport.name)
            .put("device_name", deviceName)
            .put("plain_files", plainFiles) // a video, an app, a script: nothing to unpack
            .put("parts", partsJson)
        exec(
            request(config, "/api/v1/batches").post(body.toString().toRequestBody("application/json".toMediaType())).build()
        ).use { resp ->
            if (resp.code == 507) {
                // The PC has no room for this game yet (another one may still be unpacking).
                val info = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
                val gb = { bytes: Long -> String.format(java.util.Locale.US, "%.1f GB", bytes / 1_073_741_824.0) }
                throw PcFullException(
                    if (info != null) {
                        "The PC is out of room: this needs ${gb(info.optLong("needed_bytes"))}, " +
                            "it has ${gb(info.optLong("free_space_bytes"))} free. Trying again by itself."
                    } else {
                        "The PC is out of room. Trying again by itself."
                    }
                )
            }
            if (!resp.isSuccessful) throw IOException("The PC refused the transfer (HTTP ${resp.code})")
        }
    }

    private fun uploadPart(
        config: PcPairingConfig,
        batchId: String,
        file: File,
        partName: String,
        expectedSha256: String,
        overwrite: Boolean,
        onProgress: (Long, Long) -> Unit
    ): BatchSyncOutcome {
        val path = "/api/v1/batches/$batchId/parts/${enc(partName)}"
        val totalLen = file.length()

        var offset = 0L
        if (!overwrite) {
            exec(request(config, path).head().build()).use { resp ->
                val onDisk = resp.header("X-Received-Bytes")?.toLongOrNull() ?: 0L
                // onDisk == totalLen: the whole part is already there; an empty PUT just verifies it.
                if (resp.isSuccessful && onDisk in 1..totalLen) offset = onDisk
            }
        }

        val remaining = totalLen - offset
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength(): Long = remaining
            override fun writeTo(sink: BufferedSink) {
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(offset)
                    val buf = ByteArray(256 * 1024)
                    var sent = offset
                    while (sent < totalLen) {
                        val r = raf.read(buf)
                        if (r <= 0) break
                        sink.write(buf, 0, r)
                        sent += r
                        onProgress(sent, totalLen)
                    }
                }
            }
        }

        val put = request(config, path)
            .header("X-Offset", offset.toString())
            .header("X-Overwrite", overwrite.toString())
            .header("X-Expected-SHA256", expectedSha256)
            .put(body)
            .build()

        exec(put).use { resp ->
            if (resp.code == 422) {
                return BatchSyncOutcome(batchId, "CORRUPT_PARTS", listOf(partName), false, "Checksum mismatch on $partName")
            }
            if (!resp.isSuccessful) throw IOException("Failed sending $partName (HTTP ${resp.code})")
            val json = JSONObject(resp.body?.string() ?: "{}")
            onProgress(totalLen, totalLen)
            return BatchSyncOutcome(
                batchId = batchId,
                status = json.optString("batch_status", "RECEIVING"),
                corruptParts = emptyList(),
                canDeleteMobileSource = json.optBoolean("can_delete_mobile_source", false),
                errorDetail = ""
            )
        }
    }

    /** Polls while the PC extracts (can be hours for a big archive), so no socket timeout cuts it off. */
    private suspend fun awaitBatchTerminalState(config: PcPairingConfig, batchId: String): BatchSyncOutcome {
        while (true) {
            val state = fetchBatch(config, batchId) ?: throw IOException("The PC forgot this transfer")
            if (state.status !in setOf("RECEIVING", "READY_TO_EXTRACT", "EXTRACTING")) return state
            delay(1500)
        }
    }

    /** null = the PC has no such batch (never created, or the PC app was restarted). */
    private fun fetchBatch(config: PcPairingConfig, batchId: String): BatchSyncOutcome? {
        exec(request(config, "/api/v1/batches/$batchId").get().build()).use { resp ->
            if (resp.code == 404) return null
            if (!resp.isSuccessful) throw IOException("PC error (HTTP ${resp.code})")
            val obj = JSONObject(resp.body?.string() ?: "{}")
            val corrupt = obj.optJSONArray("corrupt_parts")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
            val verified = obj.optJSONArray("parts")?.let { a ->
                (0 until a.length()).map { a.getJSONObject(it) }
                    .filter { it.optString("status") == "VERIFIED" }
                    .map { it.optString("part_name") }
                    .toSet()
            } ?: emptySet()
            return BatchSyncOutcome(
                batchId = batchId,
                status = obj.optString("status", "UNKNOWN"),
                corruptParts = corrupt,
                canDeleteMobileSource = obj.optBoolean("can_delete_mobile_source", false),
                errorDetail = obj.optString("error_detail", ""),
                verifiedParts = verified
            )
        }
    }
}
