package com.tessura.mobile.ui

import android.app.Application
import android.os.Build
import android.os.Environment
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tessura.mobile.data.AppStore
import com.tessura.mobile.data.Notifier
import com.tessura.mobile.data.NotifyKind
import com.tessura.mobile.engine.DownloadOptions
import com.tessura.mobile.engine.DownloadStateStore
import com.tessura.mobile.engine.DownloadStatus
import com.tessura.mobile.engine.DownloadTask
import com.tessura.mobile.engine.LinkParser
import com.tessura.mobile.engine.PcPostDownloadRule
import com.tessura.mobile.engine.SegmentedDownloadEngine
import com.tessura.mobile.engine.TransferAction
import com.tessura.mobile.engine.TransportMode
import com.tessura.mobile.service.OvernightKeepAliveService
import com.tessura.mobile.transfer.BatchSyncOutcome
import com.tessura.mobile.transfer.PcFullException
import com.tessura.mobile.transfer.PcPairingConfig
import com.tessura.mobile.transfer.PcTransferClient
import com.tessura.mobile.transfer.SendEvent
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Where one game is on its way from a link to the PC. */
enum class Stage {
    DOWNLOADING, PAUSED, LINK_EXPIRED, DOWNLOAD_FAILED, // getting it onto the phone
    READY, QUEUED, SENDING, SEND_PAUSED, LOST,          // getting it to the PC
    UNPACKING, PART_FAILED, NEEDS_PASSWORD, DONE, ERROR // the PC's verdict
}

data class PartUi(
    val id: String,
    val name: String,
    val number: Int,
    val total: Long,
    val downloaded: Long,
    val speed: Long,
    val status: DownloadStatus,
    val onPhone: Boolean
)

data class SendUi(
    val stage: Stage,
    val verified: Set<String> = emptySet(),
    val corrupt: List<String> = emptyList(),
    val current: String? = null,
    val currentSent: Long = 0,
    val currentTotal: Long = 0,
    val speedBps: Long = 0,
    val detail: String = "",
    /** When every part reached the PC: the rocket launches off this. */
    val launchedAt: Long = 0,
    val freedBytes: Long = 0,
    val retryAt: Long = 0,
    val autoResendAt: Long = 0
)

data class GroupUi(
    val key: String,
    val name: String,
    val parts: List<PartUi>,
    val stage: Stage,
    val send: SendUi?,
    val pcId: String,
    val move: Boolean,
    val hasPassword: Boolean
) {
    val totalBytes: Long get() = parts.sumOf { it.total }
    val downloadedBytes: Long get() = parts.sumOf { it.downloaded }
    val downloadSpeed: Long get() = parts.sumOf { it.speed }
}

data class PcUi(val config: PcPairingConfig, val online: Boolean)

data class TessuraUi(
    val groups: List<GroupUi> = emptyList(),
    val pcs: List<PcUi> = emptyList(),
    val defaultPcId: String = PcPairingConfig.USB_ID,
    val move: Boolean = true,
    val autoExtract: Boolean = true,
    val connections: Int = 8,
    val notifyOn: Boolean = true,
    val notifyKinds: Map<NotifyKind, Boolean> = emptyMap(),
    val speedNote: String = "",
    val message: String = ""
)

/** One game from the Add links sheet: its own links, password and destination PC. */
data class AddGroup(val key: String, val urls: List<String>, val password: String, val pcId: String)

class TessuraViewModel(app: Application) : AndroidViewModel(app) {
    private val appStore = AppStore(app)
    private val notifier = Notifier(app, appStore)
    private val pcClient = PcTransferClient(appStore.deviceId, Build.MODEL)
    private val downloadDir = File(app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: app.filesDir, "TessuraParts")

    private val _ui = MutableStateFlow(TessuraUi())
    val ui: StateFlow<TessuraUi> = _ui.asStateFlow()

    // Send state lives per game, so two games never share progress, password or PC.
    private val sends = ConcurrentHashMap<String, SendUi>()
    private val sendJobs = ConcurrentHashMap<String, Job>()
    private val pendingExtract = ConcurrentHashMap<String, String>()
    private val groupPc = ConcurrentHashMap(appStore.groupPcs())
    private val doneKeys: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply { addAll(appStore.doneGroups()) }
    private val lastStatus = ConcurrentHashMap<String, DownloadStatus>()
    /** One game sends at a time, in the order they became ready. */
    private val sendMutex = Mutex()
    @Volatile private var activeKey: String? = null

    private var lanPcs: List<PcPairingConfig> = appStore.loadPcs()
    private val online = ConcurrentHashMap<String, Boolean>()
    @Volatile private var usbPcName: String? = null

    // Declared before `init` on purpose: init publishes, which reads these.
    private var keepAliveText = ""
    private var keepAliveAt = 0L
    private var progressAt = 0L
    private var progressBytes = 0L

    private val engine = SegmentedDownloadEngine(
        downloadDir = downloadDir,
        store = DownloadStateStore(app),
        onTasksUpdated = { updated ->
            for (t in updated) {
                val prev = lastStatus.put(t.taskId, t.status)
                if (prev != null && prev != t.status) onDownloadStatusChanged(t)
            }
            publish()
        },
        // The engine fires this once per game, when that game's own parts are all downloaded.
        onArchiveGroupReadyForPc = { groupName, _ -> send(groupName.lowercase()) }
    )

    init {
        engine.snapshotTasks().forEach { lastStatus[it.taskId] = it.status }
        publish()
        // A transfer that was cut off by closing the app picks up where it stopped.
        _ui.value.groups.filter { it.stage == Stage.READY && appStore.batchId(it.key) != null }.forEach { send(it.key) }
        refreshPcs()
    }

    // ------------------------------------------------------------------ state

    private fun keyOf(t: DownloadTask): String = LinkParser.groupNameOf(t.fileName).lowercase()
    private fun tasksOf(key: String): List<DownloadTask> =
        engine.snapshotTasks().filter { keyOf(it) == key }.sortedBy { it.partDescriptor?.partNumber ?: 1 }

    private fun allPcs(): List<PcPairingConfig> =
        listOf(PcPairingConfig.Usb.copy(pcName = usbPcName ?: "USB cable")) + lanPcs

    private fun pcFor(key: String): PcPairingConfig {
        val id = groupPc[key] ?: appStore.defaultPcId
        return allPcs().firstOrNull { it.id == id } ?: allPcs().first()
    }

    private fun stageOf(key: String, parts: List<PartUi>, send: SendUi?): Stage {
        val st = parts.map { it.status }
        return when {
            DownloadStatus.LINK_EXPIRED in st -> Stage.LINK_EXPIRED
            DownloadStatus.FAILED in st -> Stage.DOWNLOAD_FAILED
            st.any { it == DownloadStatus.DOWNLOADING || it == DownloadStatus.PROBING || it == DownloadStatus.QUEUED } -> Stage.DOWNLOADING
            st.any { it != DownloadStatus.COMPLETED } -> Stage.PAUSED
            send != null -> send.stage
            key in doneKeys || parts.none { it.onPhone } -> Stage.DONE
            else -> Stage.READY
        }
    }

    private fun buildGroups(): List<GroupUi> =
        engine.snapshotTasks().groupBy(::keyOf).map { (key, list) ->
            val sorted = list.sortedBy { it.partDescriptor?.partNumber ?: 1 }
            val parts = sorted.mapIndexed { i, t ->
                PartUi(
                    id = t.taskId,
                    name = t.fileName,
                    number = t.partDescriptor?.partNumber ?: (i + 1),
                    total = t.totalBytes,
                    downloaded = if (t.status == DownloadStatus.COMPLETED) t.totalBytes else t.downloadedBytes,
                    speed = t.speedBytesPerSec,
                    status = t.status,
                    onPhone = t.targetFile.exists()
                )
            }
            val send = sends[key]
            val rule = sorted.first().pcRule
            GroupUi(
                key = key,
                name = LinkParser.groupNameOf(sorted.first().fileName),
                parts = parts,
                stage = stageOf(key, parts, send),
                send = send,
                pcId = pcFor(key).id,
                move = rule.action == TransferAction.CUT_TO_PC,
                hasPassword = !rule.archivePassword.isNullOrEmpty()
            )
        }

    private fun publish() {
        val groups = buildGroups()
        _ui.update {
            it.copy(
                groups = groups,
                pcs = allPcs().map { pc -> PcUi(pc, online[pc.id] == true) },
                defaultPcId = appStore.defaultPcId,
                move = appStore.moveByDefault,
                autoExtract = appStore.autoExtract,
                connections = appStore.connections,
                notifyOn = appStore.notifyOn,
                notifyKinds = NotifyKind.entries.associateWith { k -> appStore.notifyKind(k) }
            )
        }
        syncKeepAlive(groups)
    }

    private fun updateSend(key: String, f: (SendUi) -> SendUi) {
        sends.computeIfPresent(key) { _, s -> f(s) }
        publish()
    }

    private fun say(text: String) = _ui.update { it.copy(message = text) }
    fun consumeMessage() = _ui.update { it.copy(message = "") }

    // The foreground service keeps the phone awake and carries the live progress notification.
    private fun syncKeepAlive(groups: List<GroupUi>) {
        val sending = groups.firstOrNull { it.stage == Stage.SENDING || it.stage == Stage.UNPACKING || it.stage == Stage.LOST || it.stage == Stage.QUEUED }
        val downloading = groups.firstOrNull { it.stage == Stage.DOWNLOADING }
        val text = when {
            sending != null -> {
                val pc = pcFor(sending.key).pcName
                val s = sending.send
                when (sending.stage) {
                    Stage.LOST -> "Looking for $pc. ${sending.name} is safe and will continue."
                    Stage.UNPACKING -> "$pc is unpacking ${sending.name}"
                    else -> "Sending ${sending.name} to $pc · part ${(s?.verified?.size ?: 0) + 1} of ${sending.parts.size}" +
                        (s?.takeIf { it.speedBps > 0 }?.let { " · ${fmtBytes(it.speedBps)}/s" } ?: "")
                }
            }
            downloading != null -> "Downloading ${downloading.name} · ${percent(downloading.downloadedBytes, downloading.totalBytes)}%"
            else -> ""
        }
        val now = System.currentTimeMillis()
        if (text.isEmpty()) {
            if (keepAliveText.isNotEmpty()) OvernightKeepAliveService.stop(getApplication())
            keepAliveText = ""
        } else if (text != keepAliveText && (keepAliveText.isEmpty() || now - keepAliveAt > 2000)) {
            OvernightKeepAliveService.start(getApplication(), text)
            keepAliveText = text
            keepAliveAt = now
        }
    }

    private fun onDownloadStatusChanged(t: DownloadTask) {
        val game = LinkParser.groupNameOf(t.fileName)
        val part = "Part ${(t.partDescriptor?.partNumber ?: 1).toString().padStart(2, '0')}"
        when (t.status) {
            DownloadStatus.LINK_EXPIRED ->
                notifier.post(NotifyKind.NEEDS_YOU, t.taskId, "$part's link expired", "Paste a fresh link to keep downloading $game.")
            DownloadStatus.FAILED ->
                notifier.post(NotifyKind.FAILED, t.taskId, "$part of $game stopped downloading", t.errorMessage ?: "Open Tessura to try again.")
            else -> Unit
        }
    }

    // ------------------------------------------------------------------ adding and downloading

    fun knowsUrl(url: String): Boolean = engine.snapshotTasks().any { it.url == url }

    fun addLinks(groups: List<AddGroup>, move: Boolean, speedLimitKb: Long = 0, referer: String = "", cookie: String = "") {
        val options = DownloadOptions(
            parallelConnections = appStore.connections,
            speedLimitBytesPerSec = speedLimitKb.coerceAtLeast(0) * 1024L,
            referer = referer.trim().ifEmpty { null },
            cookieHeader = cookie.trim().ifEmpty { null }
        )
        var count = 0
        for (g in groups) {
            // Each game carries its own password and PC on its own parts.
            val rule = PcPostDownloadRule(
                selectedForPc = true,
                action = if (move) TransferAction.CUT_TO_PC else TransferAction.COPY_TO_PC,
                autoExtractOnPc = appStore.autoExtract,
                archivePassword = g.password.ifBlank { null }
            )
            setGroupPc(g.key, g.pcId, retry = false)
            doneKeys.remove(g.key)
            appStore.setDone(g.key, false)
            for (url in g.urls.filterNot(::knowsUrl)) {
                engine.enqueueUrl(url = url, options = options, pcRule = rule)
                count++
            }
        }
        say(if (count == 0) "Those links are already here." else "Downloading $count ${if (count == 1) "part" else "parts"}.")
    }

    fun pauseDownloads(key: String) = tasksOf(key).filter { it.status != DownloadStatus.COMPLETED }.forEach { engine.pause(it.taskId) }

    fun resumeDownloads(key: String) = tasksOf(key).filter { it.status != DownloadStatus.COMPLETED }.forEach { engine.startOrResume(it.taskId) }

    /** A fresh link for an expired part: matched by file name, else the first expired part. */
    fun refreshLink(key: String, newUrl: String) {
        val expired = tasksOf(key).filter { it.status == DownloadStatus.LINK_EXPIRED }
        val target = expired.firstOrNull { it.fileName.equals(LinkParser.fileNameOf(newUrl), ignoreCase = true) } ?: expired.firstOrNull()
        if (target == null) return say("No part is waiting for a link.")
        engine.refreshDownloadLinkAndResume(target.taskId, newUrl) { err -> say(err) }
    }

    /** Stop a game for good: off the list, and optionally off the phone. */
    fun removeGroup(key: String, deleteFiles: Boolean) {
        stopSending(key)
        sends.remove(key)
        appStore.setBatchId(key, null)
        doneKeys.remove(key)
        appStore.setDone(key, false)
        engine.removeOrDeleteTasks(tasksOf(key).map { it.taskId }, deleteLocalFile = deleteFiles)
        publish()
    }

    fun setPassword(key: String, password: String) {
        val tasks = tasksOf(key)
        val rule = tasks.firstOrNull()?.pcRule ?: return
        engine.updatePcRuleForTasks(tasks.map { it.taskId }, rule.copy(archivePassword = password.ifBlank { null }))
    }

    // ------------------------------------------------------------------ sending

    fun send(key: String) {
        if (sendJobs[key]?.isActive == true) return
        sends[key] = (sends[key] ?: SendUi(Stage.QUEUED)).copy(stage = Stage.QUEUED, retryAt = 0, autoResendAt = 0)
        publish()
        sendJobs[key] = viewModelScope.launch {
            sendMutex.withLock {
                activeKey = key
                try { runSend(key) } finally { activeKey = null }
            }
        }
    }

    private suspend fun runSend(key: String) {
        var attempt = 0
        var lostNotified = false
        while (true) {
            val tasks = tasksOf(key).filter { it.targetFile.exists() }
            val pc = pcFor(key)
            if (tasks.isEmpty()) {
                updateSend(key) { it.copy(stage = Stage.ERROR, detail = "The files are no longer on this phone.") }
                return
            }
            val rule = tasks.first().pcRule
            val name = LinkParser.groupNameOf(tasks.first().fileName)
            val batchId = appStore.batchId(key) ?: UUID.randomUUID().toString().also { appStore.setBatchId(key, it) }
            val onEvent = { e: SendEvent -> onSendEvent(key, name, pc, e) }
            try {
                val corrupt = sends[key]?.corrupt.orEmpty()
                val password = pendingExtract[key]
                updateSend(key) { it.copy(stage = if (password != null) Stage.UNPACKING else Stage.SENDING, retryAt = 0, autoResendAt = 0, detail = "") }
                val outcome = when {
                    password != null -> pcClient.extract(pc, batchId, password)
                    corrupt.isNotEmpty() -> pcClient.resendParts(pc, batchId, tasks.filter { it.fileName in corrupt }, rule.archivePassword, onEvent)
                    else -> pcClient.sendBatch(
                        pc, batchId, name, tasks, rule.action, rule.autoExtractOnPc, rule.archivePassword, Build.MODEL, onEvent
                    )
                }
                pendingExtract.remove(key)
                if (lostNotified) notifier.clear(NotifyKind.PC_LOST, key)
                if (settle(key, name, pc, tasks, rule, outcome)) return
                // A part arrived broken: the phone still has its copy, so send that part again.
                if (++attempt > 2) {
                    updateSend(key) { it.copy(autoResendAt = 0, detail = "The copy on this phone looks broken too. Download that part again.") }
                    return
                }
                delay(RESEND_MS)
            } catch (e: PcFullException) {
                // The PC is fine, just full. Keep the game here and ask again in a minute.
                currentCoroutineContext().ensureActive()
                updateSend(key) { it.copy(stage = Stage.QUEUED, speedBps = 0, retryAt = 0, detail = e.message.orEmpty()) }
                delay(SPACE_RETRY_MS)
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive() // pause and cancel also surface as IOException
                updateSend(key) { it.copy(stage = Stage.LOST, speedBps = 0, retryAt = System.currentTimeMillis() + RETRY_MS, detail = e.message.orEmpty()) }
                if (!lostNotified) {
                    notifier.post(NotifyKind.PC_LOST, key, "Lost ${pc.pcName}", "$name is safe on this phone. Trying again by itself.")
                    lostNotified = true
                }
                delay(RETRY_MS)
            }
        }
    }

    private fun onSendEvent(key: String, game: String, pc: PcPairingConfig, e: SendEvent) {
        when (e) {
            is SendEvent.Progress -> {
                val now = System.currentTimeMillis()
                val dt = now - progressAt
                if (dt < 250 && e.sent < e.total) return
                val speed = if (dt in 1..5000 && e.sent >= progressBytes) (e.sent - progressBytes) * 1000 / dt else 0L
                progressAt = now
                progressBytes = e.sent
                updateSend(key) { s ->
                    s.copy(stage = Stage.SENDING, current = e.part, currentSent = e.sent, currentTotal = e.total,
                        speedBps = if (speed > 0) (s.speedBps * 7 + speed * 3) / 10 else s.speedBps)
                }
            }
            is SendEvent.Verified -> {
                progressBytes = 0
                updateSend(key) { it.copy(verified = it.verified + e.part, corrupt = it.corrupt - e.part, current = null) }
                notifier.post(NotifyKind.PART, key, "$game: ${e.part} is on ${pc.pcName}", "Checked and matching.")
            }
            SendEvent.AllSent ->
                updateSend(key) { it.copy(stage = Stage.UNPACKING, speedBps = 0, current = null, launchedAt = System.currentTimeMillis()) }
        }
    }

    /** Apply the PC's verdict. Returns false when a broken part should be sent again. */
    private fun settle(
        key: String, name: String, pc: PcPairingConfig, tasks: List<DownloadTask>, rule: PcPostDownloadRule, outcome: BatchSyncOutcome
    ): Boolean {
        when (outcome.status) {
            "EXTRACTED", "COMPLETED" -> {
                // The only place phone files are deleted: after the PC confirmed every part and the extraction.
                var freed = 0L
                if (rule.action == TransferAction.CUT_TO_PC && outcome.canDeleteMobileSource) {
                    for (t in tasks) {
                        val len = t.targetFile.length()
                        if (t.targetFile.delete()) freed += len
                    }
                }
                appStore.setBatchId(key, null)
                appStore.setDone(key, true)
                doneKeys.add(key)
                updateSend(key) { it.copy(stage = Stage.DONE, verified = tasks.map { t -> t.fileName }.toSet(), corrupt = emptyList(), freedBytes = freed, detail = "") }
                notifier.post(
                    NotifyKind.DONE, key, "$name is on ${pc.pcName}",
                    (if (outcome.status == "EXTRACTED") "Extracted." else "All parts arrived.") +
                        if (freed > 0) " Freed ${fmtBytes(freed)} on this phone." else ""
                )
            }
            "CORRUPT_PARTS" -> {
                val bad = tasks.map { it.fileName }.filter { n -> outcome.corruptParts.any { it.equals(n, ignoreCase = true) } }
                updateSend(key) {
                    it.copy(stage = Stage.PART_FAILED, corrupt = bad, verified = it.verified - bad.toSet(), speedBps = 0,
                        autoResendAt = if (bad.isEmpty()) 0 else System.currentTimeMillis() + RESEND_MS, detail = outcome.errorDetail)
                }
                notifier.post(NotifyKind.FAILED, key, "A part of $name arrived broken", "This phone still has its copy. Sending it again.")
                return bad.isEmpty()
            }
            "PASSWORD_REQUIRED", "WRONG_PASSWORD" -> {
                updateSend(key) { it.copy(stage = Stage.NEEDS_PASSWORD, detail = if (outcome.status == "WRONG_PASSWORD") "That password didn't work." else "") }
                notifier.post(NotifyKind.NEEDS_YOU, key, "$name needs its password", "Type it in Tessura to finish extracting on ${pc.pcName}.")
            }
            else -> updateSend(key) { it.copy(stage = Stage.ERROR, detail = outcome.errorDetail.ifEmpty { "The PC reported: ${outcome.status}" }) }
        }
        return true
    }

    private fun stopSending(key: String) {
        sendJobs.remove(key)?.cancel()
        if (activeKey == key) pcClient.cancelActive()
    }

    fun pauseSend(key: String) {
        stopSending(key)
        updateSend(key) { it.copy(stage = Stage.SEND_PAUSED, speedBps = 0) }
    }

    /** "Not now" on the resend countdown: leave the broken part marked and wait for the user. */
    fun holdResend(key: String) {
        stopSending(key)
        updateSend(key) { it.copy(autoResendAt = 0) }
    }

    fun retryNow(key: String) {
        stopSending(key)
        send(key)
    }

    /** Cancel a transfer. Nothing on the phone is touched; parts on the PC stay unless asked. */
    fun cancelSend(key: String, removeFromPc: Boolean) {
        val pc = pcFor(key)
        val batchId = appStore.batchId(key)
        val onPc = tasksOf(key).map { it.fileName }
        stopSending(key)
        sends.remove(key)
        if (removeFromPc && batchId != null) {
            appStore.setBatchId(key, null)
            viewModelScope.launch { pcClient.removeFromPc(pc, batchId, onPc) }
        }
        publish()
    }

    fun submitPassword(key: String, password: String) {
        if (password.isBlank()) return
        setPassword(key, password)
        pendingExtract[key] = password
        retryNow(key)
    }

    // ------------------------------------------------------------------ PCs

    fun refreshPcs() {
        viewModelScope.launch {
            allPcs().map { pc -> async { pc to pcClient.checkPcStatus(pc) } }.awaitAll().forEach { (pc, result) ->
                online[pc.id] = result.isSuccess
                if (pc.transport == TransportMode.USB) usbPcName = result.getOrNull() ?: usbPcName
            }
            publish()
        }
    }

    fun addPcFromQr(raw: String) {
        val scanned = runCatching { PcPairingConfig.fromQrJson(raw) }.getOrNull() ?: return say("That isn't a Tessura pairing code.")
        viewModelScope.launch {
            val cfg = pcClient.pair(scanned) // swaps the shared code for this phone's own key
            lanPcs = lanPcs.filter { it.id != cfg.id } + cfg
            appStore.savePcs(lanPcs)
            // The first PC paired over Wi-Fi becomes the default unless a cable is already working.
            if (lanPcs.size == 1 && online[PcPairingConfig.USB_ID] != true) appStore.defaultPcId = cfg.id
            say("Paired with ${cfg.pcName}.")
            refreshPcs()
        }
    }

    fun forgetPc(id: String) {
        lanPcs = lanPcs.filter { it.id != id }
        appStore.savePcs(lanPcs)
        if (appStore.defaultPcId == id) appStore.defaultPcId = PcPairingConfig.USB_ID
        publish()
    }

    fun setDefaultPc(id: String) {
        appStore.defaultPcId = id
        publish()
    }

    /** Point one game at a PC. Mid-transfer this continues on the new PC. */
    fun setGroupPc(key: String, id: String, retry: Boolean = true) {
        groupPc[key] = id
        appStore.setGroupPc(key, id)
        if (retry && sends[key]?.stage in setOf(Stage.LOST, Stage.QUEUED, Stage.SENDING)) {
            appStore.setBatchId(key, null)
            retryNow(key)
        } else {
            publish()
        }
    }

    fun testSpeed(id: String) {
        val pc = allPcs().firstOrNull { it.id == id } ?: return
        _ui.update { it.copy(speedNote = "Timing ${pc.pcName}…") }
        viewModelScope.launch {
            val note = pcClient.measureSendSpeed(pc).fold(
                onSuccess = { m ->
                    val secs = (10 * 1024 / m.megabytesPerSec.coerceAtLeast(0.1)).toLong()
                    "${pc.pcName}: ${"%.1f".format(m.megabytesPerSec)} MB/s. A 10 GB game takes about ${fmtDuration(secs)}."
                },
                onFailure = { "Couldn't reach ${pc.pcName}." }
            )
            _ui.update { it.copy(speedNote = note) }
        }
    }

    // ------------------------------------------------------------------ settings

    fun setMove(v: Boolean) { appStore.moveByDefault = v; publish() }
    fun setAutoExtract(v: Boolean) { appStore.autoExtract = v; publish() }
    fun setConnections(v: Int) { appStore.connections = v; publish() }
    fun setNotifyOn(v: Boolean) { appStore.notifyOn = v; publish() }
    fun setNotifyKind(kind: NotifyKind, v: Boolean) { appStore.setNotifyKind(kind, v); publish() }

    private companion object {
        const val RETRY_MS = 5000L
        const val SPACE_RETRY_MS = 60_000L
        const val RESEND_MS = 3000L
    }
}

fun fmtBytes(n: Long): String {
    if (n < 1024) return "$n B"
    val units = listOf("KB", "MB", "GB", "TB")
    var v = n.toDouble()
    var i = -1
    while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
    return if (v >= 100) "${v.toLong()} ${units[i]}" else "${"%.1f".format(v)} ${units[i]}"
}

fun fmtDuration(seconds: Long): String = when {
    seconds < 60 -> "${seconds.coerceAtLeast(1)} s"
    seconds < 3600 -> "${(seconds + 30) / 60} min"
    else -> "${"%.1f".format(seconds / 3600.0)} h"
}

fun percent(done: Long, total: Long): Int = if (total <= 0) 0 else (done * 100 / total).toInt().coerceIn(0, 100)
