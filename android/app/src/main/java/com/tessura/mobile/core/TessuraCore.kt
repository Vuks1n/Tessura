package com.tessura.mobile.core

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.SoundPool
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import androidx.compose.runtime.Stable
import com.tessura.mobile.R
import com.tessura.mobile.data.AppStore
import com.tessura.mobile.data.Notifier
import com.tessura.mobile.data.NotifyKind
import com.tessura.mobile.engine.DownloadOptions
import com.tessura.mobile.engine.DownloadStateStore
import com.tessura.mobile.engine.DownloadStatus
import com.tessura.mobile.engine.DownloadTask
import com.tessura.mobile.engine.FileKind
import com.tessura.mobile.engine.LinkParser
import com.tessura.mobile.engine.PcPostDownloadRule
import com.tessura.mobile.engine.QueueConfig
import com.tessura.mobile.engine.SegmentedDownloadEngine
import com.tessura.mobile.engine.TransferAction
import com.tessura.mobile.engine.TransportMode
import com.tessura.mobile.service.OvernightKeepAliveService
import com.tessura.mobile.service.ScheduleReceiver
import com.tessura.mobile.transfer.BatchSyncOutcome
import com.tessura.mobile.transfer.PcFullException
import com.tessura.mobile.transfer.PcPairingConfig
import com.tessura.mobile.transfer.PcTransferClient
import com.tessura.mobile.transfer.SendEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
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
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Everything the app does, in one place that outlives the screen: downloads, queues, sending to
 * PCs. It belongs to the app process, not to an Activity, so closing the window does not stop a
 * download or a transfer while the keep-alive service holds the process.
 */
@Stable // the screens hold one instance for the life of the app; this lets Compose skip work
class TessuraCore private constructor(private val app: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val store = AppStore(app)
    private val notifier = Notifier(app, store)
    private val pcClient = PcTransferClient(store.deviceId, Build.MODEL)
    private val sounds = Sounds(app)
    val downloadDir: File = pickDownloadDir()

    private val _state = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = _state.asStateFlow()

    @Volatile private var queues: List<QueueConfig> = store.loadQueues()
    /** A queue the user started (true) or stopped (false) by hand, overriding its schedule. */
    private val forced = ConcurrentHashMap<String, Boolean>()

    // Send state lives per download, so two games never share progress, password or PC.
    private val sends = ConcurrentHashMap<String, SendUi>()
    private val sendJobs = ConcurrentHashMap<String, Job>()
    private val pendingExtract = ConcurrentHashMap<String, String>()
    private val onPc = ConcurrentHashMap(store.onPc())
    private val lastStatus = ConcurrentHashMap<String, DownloadStatus>()
    /** One download is sent at a time, in the order they were asked for. */
    private val sendMutex = Mutex()
    @Volatile private var activeKey: String? = null
    @Volatile private var lastAdded: List<String> = emptyList()

    private var lanPcs: List<PcPairingConfig> = store.loadPcs()
    private val online = ConcurrentHashMap<String, Boolean>()
    @Volatile private var usbPcName: String? = null

    private var keepAliveText = ""
    private var keepAliveAwake = false
    private var keepAliveAt = 0L
    private var progressAt = 0L
    private var progressBytes = 0L

    /** Rebuilding the screen's state is asked for many times a second; this runs it at most ~12. */
    private val dirty = Channel<Unit>(Channel.CONFLATED)

    /**
     * Everything a tap asks for runs here, one after another, off the screen's thread: saving to
     * the database and closing a connection must never make a button feel slow.
     */
    private val actions = CoroutineScope(SupervisorJob() + Executors.newSingleThreadExecutor().asCoroutineDispatcher())

    private fun act(block: () -> Unit) {
        actions.launch { runCatching(block) }
    }

    private val http = OkHttpClient()
    private val version: String = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull() ?: "0"

    private val engine = SegmentedDownloadEngine(
        downloadDir = downloadDir,
        store = DownloadStateStore(app),
        queues = { queues },
        mayRun = { blockReason(it) == null },
        onTasksUpdated = { updated ->
            for (t in updated) {
                val prev = lastStatus.put(t.taskId, t.status)
                if (prev != null && prev != t.status) onDownloadStatusChanged(t)
            }
            publish()
        },
        onTaskFinished = { onDownloaded(it) }
    )

    init {
        engine.snapshotTasks().forEach { lastStatus[it.taskId] = it.status }
        scope.launch {
            for (ignored in dirty) {
                rebuild()
                delay(80)
            }
        }
        scope.launch {
            // Wi-Fi, the charger and the clock are checked here rather than through system broadcasts.
            while (true) {
                delay(30_000)
                tick()
            }
        }
        rebuild()
        // A transfer cut off by closing the app picks up where it stopped.
        _state.value.items.filter { it.stage == Stage.ON_PHONE && store.batchId(it.key) != null }.forEach { send(it.key) }
        engine.pump()
        armAlarm()
        refreshPcs()
        if (store.updateCheck && System.currentTimeMillis() - store.updateCheckedAt > 6 * 60 * 60 * 1000L) checkForUpdate(announce = true)
    }

    // ------------------------------------------------------------------ updates

    /** Look on GitHub for a newer release. It only looks; the user decides whether to get it. */
    fun checkForUpdate(announce: Boolean = false) {
        if (!announce) _state.update { it.copy(updateNote = "Looking…") }
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                val request = Request.Builder()
                    .url("https://api.github.com/repos/$REPO/releases/latest")
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "tessura-android")
                    .build()
                http.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    val release = JSONObject(resp.body?.string() ?: "{}")
                    val tag = release.optString("tag_name")
                    if (!isNewer(tag, version)) return@use null
                    val assets = release.optJSONArray("assets")
                    var url = release.optString("html_url", REPO_URL)
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val link = assets.getJSONObject(i).optString("browser_download_url")
                            if (link.endsWith(".apk", ignoreCase = true)) url = link
                        }
                    }
                    UpdateUi(tag.trimStart('v', 'V'), url)
                }
            }
            store.updateCheckedAt = System.currentTimeMillis()
            val found = result.getOrNull()
            _state.update {
                it.copy(
                    update = found,
                    // The check at start stays quiet unless it finds something; "Check now" always answers.
                    updateNote = when {
                        found != null || announce -> ""
                        result.isFailure -> "The project page did not answer. It has no release yet, is still private, or the phone is offline."
                        else -> "Tessura $version is the newest."
                    }
                )
            }
            if (found != null && announce) say("Tessura ${found.version} is out. See Settings.")
        }
    }

    fun setUpdateCheck(on: Boolean) {
        store.updateCheck = on
        if (!on) _state.update { it.copy(update = null, updateNote = "") }
        publish()
    }

    // ------------------------------------------------------------------ building what the screen shows

    private fun keyOf(t: DownloadTask): String = LinkParser.groupNameOf(t.fileName).lowercase()

    private fun tasksOf(key: String): List<DownloadTask> =
        engine.snapshotTasks().filter { keyOf(it) == key }.sortedBy { it.partDescriptor?.partNumber ?: 1 }

    private fun allPcs(): List<PcPairingConfig> =
        listOf(PcPairingConfig.Usb.copy(pcName = usbPcName ?: "USB cable")) + lanPcs

    private fun pcOf(rule: PcPostDownloadRule, pcs: List<PcPairingConfig> = allPcs()): PcPairingConfig {
        val id = rule.pcId ?: store.defaultPcId
        return pcs.firstOrNull { it.id == id } ?: pcs.firstOrNull { it.id == store.defaultPcId } ?: pcs.first()
    }

    private fun queueOf(task: DownloadTask, known: List<QueueConfig> = queues): QueueConfig =
        known.firstOrNull { it.id == task.options.queueId } ?: known.first()

    /** null when the queue may download right now; otherwise what it is waiting for. */
    private fun blockReason(queue: QueueConfig): String? {
        val force = forced[queue.id]
        if (force == false) return "Stopped"
        val now = Calendar.getInstance()
        val day = ((now.get(Calendar.DAY_OF_WEEK) + 5) % 7) + 1 // Calendar counts from Sunday = 1; we count from Monday = 1
        val minute = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        if (force != true && !queue.windowOpen(day, minute)) return "Starts at ${fmtClock(queue.startMin)}"
        if ((queue.wifiOnly || store.wifiOnly) && !onWifi()) return "Waiting for Wi-Fi"
        if (queue.chargingOnly && !charging()) return "Waiting for the charger"
        return null
    }

    private fun onWifi(): Boolean = runCatching {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    }.getOrDefault(true)

    private fun charging(): Boolean = runCatching {
        (app.getSystemService(Context.BATTERY_SERVICE) as BatteryManager).isCharging
    }.getOrDefault(true)

    private fun stageOf(key: String, tasks: List<DownloadTask>, send: SendUi?): Stage {
        val st = tasks.map { it.status }
        return when {
            DownloadStatus.LINK_EXPIRED in st -> Stage.LINK_EXPIRED
            DownloadStatus.FAILED in st -> Stage.DOWNLOAD_FAILED
            DownloadStatus.DOWNLOADING in st -> Stage.DOWNLOADING
            DownloadStatus.ALLOCATING in st -> Stage.MAKING_ROOM
            DownloadStatus.CHECKING in st -> Stage.CHECKING
            tasks.any { it.status == DownloadStatus.PROBING && engine.isRunning(it.taskId) } -> Stage.ADDING
            DownloadStatus.QUEUED in st || DownloadStatus.PROBING in st -> Stage.WAITING
            st.any { it != DownloadStatus.COMPLETED } -> Stage.PAUSED
            send != null -> send.stage
            onPc.containsKey(key) -> Stage.ON_PC
            else -> Stage.ON_PHONE
        }
    }

    private fun extOf(task: DownloadTask): String {
        val format = task.partDescriptor?.format
        if (format != null) return if (format == "split") "PART" else format.uppercase()
        val ext = task.fileName.substringAfterLast('.', "")
        return if (ext.isEmpty() || ext.length > 4) "FILE" else ext.uppercase()
    }

    private fun buildItems(): List<ItemUi> {
        val pcs = allPcs()
        val known = queues
        return engine.snapshotTasks().groupBy(::keyOf).map { (key, list) ->
            val sorted = list.sortedBy { it.partDescriptor?.partNumber ?: 1 }
            val first = sorted.first()
            val parts = sorted.mapIndexed { i, t ->
                val total = if (t.totalBytes > 0) t.totalBytes else t.downloadedBytes
                PartUi(
                    id = t.taskId,
                    name = t.fileName,
                    number = t.partDescriptor?.partNumber ?: (i + 1),
                    total = total,
                    downloaded = if (t.status == DownloadStatus.COMPLETED) total else t.downloadedBytes.coerceAtMost(total),
                    speed = t.speedBytesPerSec,
                    status = t.status
                )
            }
            val send = sends[key]
            val rule = first.pcRule
            val pc = pcOf(rule, pcs)
            val queue = queueOf(first, known)
            val stage = stageOf(key, sorted, send)
            ItemUi(
                key = key,
                name = LinkParser.groupNameOf(first.fileName),
                ext = extOf(first),
                kind = FileKind.of(first.fileName),
                isArchive = first.partDescriptor != null,
                parts = parts,
                stage = stage,
                send = send,
                pcId = pc.id,
                pcName = pc.pcName,
                queueId = queue.id,
                queueName = queue.name,
                sendWhenDone = rule.selectedForPc,
                hasPassword = !rule.archivePassword.isNullOrEmpty(),
                detail = when (stage) {
                    Stage.WAITING -> blockReason(queue) ?: "Waiting its turn"
                    Stage.DOWNLOAD_FAILED, Stage.LINK_EXPIRED -> sorted.firstNotNullOfOrNull { it.errorMessage }.orEmpty()
                    else -> send?.detail.orEmpty()
                },
                onPcName = onPc[key].orEmpty(),
                path = first.targetFile.absolutePath
            )
        }.asReversed() // newest first
    }

    private fun rebuild() {
        val items = buildItems()
        val known = queues
        val tasks = engine.snapshotTasks()
        _state.update { old ->
            old.copy(
                items = items,
                pcs = allPcs().map { pc -> PcUi(pc, online[pc.id] == true) },
                defaultPcId = store.defaultPcId,
                queues = known.map { q ->
                    val reason = blockReason(q)
                    val waiting = tasks.count { queueOf(it, known).id == q.id && it.status != DownloadStatus.COMPLETED }
                    QueueUi(q, waiting, reason == null, reason ?: if (waiting > 0) "Running" else "Nothing waiting")
                },
                settings = SettingsUi(
                    connections = store.connections,
                    speedLimitMb = store.speedLimitMb,
                    wifiOnly = store.wifiOnly,
                    move = store.moveByDefault,
                    autoExtract = store.autoExtract,
                    sounds = store.sounds,
                    notify = NotifyKind.entries.associateWith { k -> store.notifyEnabled(k) },
                    saveTo = downloadDir.absolutePath.substringAfter("/storage/emulated/0/"),
                    freeBytes = downloadDir.usableSpace,
                    updateCheck = store.updateCheck,
                    version = version
                )
            )
        }
        syncKeepAlive(items)
    }

    private fun publish() {
        dirty.trySend(Unit)
    }

    private fun updateSend(key: String, f: (SendUi) -> SendUi) {
        sends.computeIfPresent(key) { _, s -> f(s) }
        publish()
    }

    private fun say(text: String, undo: Boolean = false) = _state.update { it.copy(snack = Snack(System.nanoTime(), text, undo)) }

    fun clearSnack() = _state.update { it.copy(snack = null) }

    /** Called every half minute, and by the alarm at each queue's start and stop time. */
    fun tick() {
        runCatching {
            // Hold the CPU for a moment: when an alarm woke the phone, the downloads this starts
            // need a few seconds to bring up the keep-alive service.
            val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Tessura::Tick").acquire(10_000L)
        }
        val known = queues
        val tasks = engine.snapshotTasks()
        for ((id, on) in forced) {
            // "Start now" lasts until that queue has nothing left to do.
            if (on && tasks.none { queueOf(it, known).id == id && it.status != DownloadStatus.COMPLETED }) forced.remove(id)
        }
        engine.pump()
        armAlarm()
        publish()
    }

    /** Wake the phone at the next time any schedule starts or stops. */
    private fun armAlarm() {
        runCatching {
            val am = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = PendingIntent.getBroadcast(
                app, 1, Intent(app, ScheduleReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val marks = queues.filter { it.scheduled }.flatMap { listOf(it.startMin, it.stopMin) }
            if (marks.isEmpty()) {
                am.cancel(intent)
                return
            }
            val now = Calendar.getInstance()
            val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
            val minutesAway = marks.minOf { if (it > nowMin) it - nowMin else it + 24 * 60 - nowMin }
            val at = System.currentTimeMillis() + minutesAway * 60_000L - now.get(Calendar.SECOND) * 1000L + 2000L
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
        }
    }

    // The foreground service keeps the process alive and carries the live progress notification.
    private fun syncKeepAlive(items: List<ItemUi>) {
        val sending = items.firstOrNull { it.stage.sending }
        val downloading = items.filter { it.stage.downloading && it.stage != Stage.WAITING }
        val waiting = items.firstOrNull { it.stage == Stage.WAITING }
        val text = when {
            sending != null -> when (sending.stage) {
                Stage.PC_LOST -> "Looking for ${sending.pcName}. ${sending.name} is safe and will continue."
                Stage.UNPACKING -> "${sending.pcName} is unpacking ${sending.name}"
                Stage.SEND_QUEUED -> "${sending.name} is waiting to go to ${sending.pcName}"
                else -> "Sending ${sending.name} to ${sending.pcName}" +
                    (sending.send?.takeIf { it.speedBps > 0 }?.let { " · ${fmtBytes(it.speedBps)}/s" } ?: "")
            }
            downloading.size == 1 -> "Downloading ${downloading[0].name} · ${percent(downloading[0].downloadedBytes, downloading[0].totalBytes)}%"
            downloading.isNotEmpty() -> "Downloading ${downloading.size} files · ${fmtBytes(downloading.sumOf { it.speed })}/s"
            waiting != null -> "${waiting.name}: ${waiting.detail.replaceFirstChar { it.lowercase() }}"
            else -> ""
        }
        // Waiting for a schedule needs the process, not the CPU: no wake lock until work starts.
        val awake = sending != null || downloading.isNotEmpty()
        val now = System.currentTimeMillis()
        if (text.isEmpty()) {
            if (keepAliveText.isNotEmpty()) OvernightKeepAliveService.stop(app)
            keepAliveText = ""
        } else if ((text != keepAliveText || awake != keepAliveAwake) && (keepAliveText.isEmpty() || awake != keepAliveAwake || now - keepAliveAt > 2000)) {
            OvernightKeepAliveService.start(app, text, awake)
            keepAliveText = text
            keepAliveAwake = awake
            keepAliveAt = now
        }
    }

    private fun onDownloadStatusChanged(t: DownloadTask) {
        val name = LinkParser.groupNameOf(t.fileName)
        when (t.status) {
            DownloadStatus.LINK_EXPIRED ->
                notifier.post(NotifyKind.NEEDS_YOU, t.taskId, "A link for $name expired", "Paste a fresh link to keep downloading.")
            DownloadStatus.FAILED ->
                notifier.post(NotifyKind.NEEDS_YOU, t.taskId, "$name stopped downloading", t.errorMessage ?: "Open Tessura to try again.")
            else -> Unit
        }
    }

    /** One file finished. When that completes its whole entry, tell the user and send it if asked to. */
    private fun onDownloaded(task: DownloadTask) {
        val key = keyOf(task)
        val all = tasksOf(key)
        if (all.isEmpty() || all.any { it.status != DownloadStatus.COMPLETED }) return
        val name = LinkParser.groupNameOf(task.fileName)
        if (task.pcRule.selectedForPc) {
            send(key)
        } else {
            notifier.post(NotifyKind.DOWNLOADED, key, "$name is downloaded", fmtBytes(all.sumOf { it.targetFile.length() }))
        }
    }

    // ------------------------------------------------------------------ adding and downloading

    fun knowsUrl(url: String): Boolean = engine.snapshotTasks().any { it.url == url }

    suspend fun sizeOf(url: String): Long = engine.sizeOf(url)

    /** Add everything from the Add links sheet. Returns at once; each download appears right away. */
    fun addLinks(items: List<AddItem>, queueId: String, sendWhenDone: Boolean) = act {
        val options = DownloadOptions(
            parallelConnections = store.connections,
            speedLimitBytesPerSec = store.speedLimitMb * 1024L * 1024L,
            queueId = queueId
        )
        val added = mutableListOf<String>()
        for (item in items) {
            val rule = PcPostDownloadRule(
                selectedForPc = sendWhenDone,
                action = if (store.moveByDefault) TransferAction.CUT_TO_PC else TransferAction.COPY_TO_PC,
                autoExtractOnPc = store.autoExtract,
                archivePassword = item.password.ifBlank { null }
            )
            for (url in item.urls.filterNot(::knowsUrl)) {
                added += engine.enqueueUrl(url = url, options = options, pcRule = rule)
            }
        }
        lastAdded = added
        if (added.isEmpty()) say("Those links are already here.")
        else say(if (added.size == 1) "1 download added" else "${added.size} downloads added", undo = true)
    }

    /** Take back the last add: off the list, and whatever was already downloaded is deleted. */
    fun undoAdd() = act {
        engine.removeOrDeleteTasks(lastAdded, deleteLocalFile = true)
        lastAdded = emptyList()
        clearSnack()
    }

    /** Pause whatever this entry is doing: downloading, or sending to the PC. */
    fun pause(key: String) = act {
        val send = sends[key]
        if (send != null && tasksOf(key).all { it.status == DownloadStatus.COMPLETED }) {
            stopSending(key)
            updateSend(key) { it.copy(stage = Stage.SEND_PAUSED, speedBps = 0) }
        } else {
            tasksOf(key).filter { it.status != DownloadStatus.COMPLETED }.forEach { engine.pause(it.taskId) }
        }
    }

    /** Continue, or try again: the download if it is not finished, otherwise the transfer. */
    fun resume(key: String) = act {
        val tasks = tasksOf(key)
        if (tasks.any { it.status != DownloadStatus.COMPLETED }) {
            tasks.filter { it.status != DownloadStatus.COMPLETED && it.status != DownloadStatus.LINK_EXPIRED }.forEach { engine.resume(it.taskId) }
        } else {
            stopSending(key)
            send(key)
        }
    }

    /** A fresh link for an expired file: matched by file name, else the first expired one. */
    fun refreshLink(key: String, newUrl: String) = act {
        val url = LinkParser.extractUrls(newUrl).firstOrNull() ?: return@act say("That is not a link.")
        val expired = tasksOf(key).filter { it.status == DownloadStatus.LINK_EXPIRED || it.status == DownloadStatus.FAILED }
        val target = expired.firstOrNull { it.fileName.equals(LinkParser.fileNameOf(url), ignoreCase = true) } ?: expired.firstOrNull()
        if (target == null) return@act say("Nothing here is waiting for a link.")
        engine.refreshDownloadLinkAndResume(target.taskId, url) { err -> say(err) }
    }

    /** Take entries off the list. With [deleteFiles], also delete them from the phone. */
    fun remove(keys: Collection<String>, deleteFiles: Boolean) = act {
        for (key in keys) {
            stopSending(key)
            sends.remove(key)
            store.setBatchId(key, null)
            onPc.remove(key)
            store.setOnPc(key, null)
            engine.removeOrDeleteTasks(tasksOf(key).map { it.taskId }, deleteLocalFile = deleteFiles)
        }
        publish()
    }

    fun setPassword(key: String, password: String) = act {
        engine.updatePcRuleForTasks(tasksOf(key).map { it.taskId }) { it.copy(archivePassword = password.ifBlank { null }) }
    }

    fun setSendWhenDone(key: String, on: Boolean) = act {
        engine.updatePcRuleForTasks(tasksOf(key).map { it.taskId }) { it.copy(selectedForPc = on) }
    }

    /** Point one entry at a PC. Mid-transfer, it starts over on the new PC. */
    fun setPcFor(key: String, pcId: String) = act {
        engine.updatePcRuleForTasks(tasksOf(key).map { it.taskId }) { it.copy(pcId = pcId) }
        if (sends[key]?.stage?.sending == true) {
            store.setBatchId(key, null)
            stopSending(key)
            send(key)
        }
    }

    fun moveToQueue(keys: Collection<String>, queueId: String) = act {
        engine.setQueue(keys.flatMap { tasksOf(it) }.map { it.taskId }, queueId)
        say("Moved to ${queues.firstOrNull { it.id == queueId }?.name ?: "the queue"}")
    }

    // ------------------------------------------------------------------ queues

    /** Add a queue, or save changes to one. */
    fun saveQueue(queue: QueueConfig) {
        // The list itself changes at once, so the screen editing a queue never sees it missing.
        val old = queues.firstOrNull { it.id == queue.id }
        queues = if (old == null) queues + queue else queues.map { if (it.id == queue.id) queue else it }
        publish()
        act {
            store.saveQueues(queues)
            if (old != null && old.sendWhenDone != queue.sendWhenDone) {
                val waiting = engine.snapshotTasks().filter { queueOf(it).id == queue.id && it.status != DownloadStatus.COMPLETED }
                engine.updatePcRuleForTasks(waiting.map { it.taskId }) { it.copy(selectedForPc = queue.sendWhenDone) }
            }
            engine.pump()
            armAlarm()
            publish()
        }
    }

    fun newQueue(): String {
        val id = UUID.randomUUID().toString()
        saveQueue(QueueConfig(id = id, name = "Queue ${queues.size}", scheduled = true))
        return id
    }

    /** Its downloads move to the main queue. */
    fun deleteQueue(id: String) = act {
        if (id == QueueConfig.MAIN_ID) return@act
        queues = queues.filter { it.id != id }
        store.saveQueues(queues)
        forced.remove(id)
        engine.pump()
        armAlarm()
        publish()
    }

    /** Run a queue now regardless of its schedule, or hold it until started again. */
    fun forceQueue(id: String, run: Boolean) = act {
        forced[id] = run
        engine.pump()
        publish()
    }

    // ------------------------------------------------------------------ sending

    fun sendAll(keys: Collection<String>) = keys.forEach { send(it) }

    fun send(key: String) = act {
        if (sendJobs[key]?.isActive == true) return@act
        if (tasksOf(key).any { it.status != DownloadStatus.COMPLETED }) return@act
        onPc.remove(key)
        store.setOnPc(key, null)
        sends[key] = (sends[key] ?: SendUi(Stage.SEND_QUEUED)).copy(stage = Stage.SEND_QUEUED, detail = "")
        publish()
        sendJobs[key] = scope.launch {
            sendMutex.withLock {
                activeKey = key
                try {
                    runSend(key)
                } finally {
                    activeKey = null
                }
            }
        }
    }

    private suspend fun runSend(key: String) {
        var attempt = 0
        var lostNotified = false
        while (true) {
            val tasks = tasksOf(key).filter { it.targetFile.exists() }
            if (tasks.isEmpty()) {
                updateSend(key) { it.copy(stage = Stage.ERROR, detail = "The files are no longer on this phone.") }
                return
            }
            val rule = tasks.first().pcRule
            val pc = pcOf(rule)
            val name = LinkParser.groupNameOf(tasks.first().fileName)
            val plain = tasks.first().partDescriptor == null
            val batchId = store.batchId(key) ?: UUID.randomUUID().toString().also { store.setBatchId(key, it) }
            val onEvent = { e: SendEvent -> onSendEvent(key, e) }
            try {
                val corrupt = sends[key]?.corrupt.orEmpty()
                val password = pendingExtract[key]
                updateSend(key) { it.copy(stage = if (password != null) Stage.UNPACKING else Stage.SENDING, detail = "") }
                val outcome = when {
                    password != null -> pcClient.extract(pc, batchId, password)
                    corrupt.isNotEmpty() -> pcClient.resendParts(pc, batchId, tasks.filter { it.fileName in corrupt }, rule.archivePassword, onEvent)
                    else -> pcClient.sendBatch(
                        pc, batchId, name, tasks, rule.action, rule.autoExtractOnPc, rule.archivePassword, Build.MODEL, plain, onEvent
                    )
                }
                pendingExtract.remove(key)
                if (lostNotified) notifier.clear(NotifyKind.NEEDS_YOU, "lost:$key")
                if (settle(key, name, pc, tasks, rule, outcome)) return
                // A part arrived broken: the phone still has its copy, so send that part again.
                if (++attempt > 2) {
                    updateSend(key) { it.copy(detail = "The copy on this phone looks broken too. Download it again.") }
                    return
                }
                delay(RESEND_MS)
            } catch (e: PcFullException) {
                // The PC is fine, just full. Keep the file here and ask again in a minute.
                currentCoroutineContext().ensureActive()
                updateSend(key) { it.copy(stage = Stage.SEND_QUEUED, speedBps = 0, detail = e.message.orEmpty()) }
                delay(SPACE_RETRY_MS)
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive() // pause and cancel also surface as IOException
                updateSend(key) { it.copy(stage = Stage.PC_LOST, speedBps = 0, detail = e.message.orEmpty()) }
                if (!lostNotified) {
                    notifier.post(NotifyKind.NEEDS_YOU, "lost:$key", "Lost ${pc.pcName}", "$name is safe on this phone. Trying again by itself.")
                    lostNotified = true
                }
                delay(RETRY_MS)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Anything unexpected (a PC answering with something that is not JSON, a bad
                // address) ends this transfer with a message instead of taking the app down.
                updateSend(key) { it.copy(stage = Stage.ERROR, speedBps = 0, detail = e.message ?: "The transfer stopped unexpectedly.") }
                return
            }
        }
    }

    private fun onSendEvent(key: String, e: SendEvent) {
        when (e) {
            is SendEvent.Progress -> {
                val now = System.currentTimeMillis()
                val dt = now - progressAt
                if (dt < 250 && e.sent < e.total) return
                val speed = if (dt in 1..5000 && e.sent >= progressBytes) (e.sent - progressBytes) * 1000 / dt else 0L
                progressAt = now
                progressBytes = e.sent
                updateSend(key) { s ->
                    s.copy(
                        stage = Stage.SENDING, current = e.part, currentSent = e.sent, currentTotal = e.total,
                        speedBps = if (speed > 0) (s.speedBps * 7 + speed * 3) / 10 else s.speedBps
                    )
                }
            }
            is SendEvent.Verified -> {
                progressBytes = 0
                updateSend(key) { it.copy(verified = it.verified + e.part, corrupt = it.corrupt - e.part, current = null) }
            }
            SendEvent.AllSent -> updateSend(key) { it.copy(stage = Stage.UNPACKING, speedBps = 0, current = null) }
        }
    }

    /** Apply the PC's verdict. Returns false when a broken part should be sent again. */
    private fun settle(
        key: String, name: String, pc: PcPairingConfig, tasks: List<DownloadTask>, rule: PcPostDownloadRule, outcome: BatchSyncOutcome
    ): Boolean {
        when (outcome.status) {
            "EXTRACTED", "COMPLETED" -> {
                // The only place phone files are deleted: after the PC confirmed it has everything.
                var freed = 0L
                if (rule.action == TransferAction.CUT_TO_PC && outcome.canDeleteMobileSource) {
                    for (t in tasks) {
                        val len = t.targetFile.length()
                        if (t.targetFile.delete()) freed += len
                    }
                }
                store.setBatchId(key, null)
                store.setOnPc(key, pc.pcName)
                onPc[key] = pc.pcName
                sends.remove(key)
                publish()
                sounds.play(ok = true)
                notifier.post(
                    NotifyKind.ON_PC, key, "$name is on ${pc.pcName}",
                    (if (outcome.status == "EXTRACTED") "Unpacked and checked." else "Saved and checked.") +
                        if (freed > 0) " Freed ${fmtBytes(freed)} on this phone." else ""
                )
            }
            "CORRUPT_PARTS" -> {
                val bad = tasks.map { it.fileName }.filter { n -> outcome.corruptParts.any { it.equals(n, ignoreCase = true) } }
                updateSend(key) {
                    it.copy(
                        stage = Stage.PART_FAILED, corrupt = bad, verified = it.verified - bad.toSet(), speedBps = 0,
                        detail = if (bad.isEmpty()) outcome.errorDetail else "Arrived damaged. Sending it again."
                    )
                }
                sounds.play(ok = false)
                return bad.isEmpty()
            }
            "PASSWORD_REQUIRED", "WRONG_PASSWORD" -> {
                updateSend(key) {
                    it.copy(stage = Stage.NEEDS_PASSWORD, detail = if (outcome.status == "WRONG_PASSWORD") "That password did not open it." else "")
                }
                notifier.post(NotifyKind.NEEDS_YOU, key, "$name needs its password", "Type it in Tessura so ${pc.pcName} can unpack it.")
            }
            else -> {
                updateSend(key) { it.copy(stage = Stage.ERROR, detail = outcome.errorDetail.ifEmpty { "The PC answered: ${outcome.status}" }) }
                sounds.play(ok = false)
            }
        }
        return true
    }

    private fun stopSending(key: String) {
        sendJobs.remove(key)?.cancel()
        if (activeKey == key) pcClient.cancelActive()
    }

    /** Cancel a transfer. Nothing on the phone is touched; what reached the PC is removed if asked. */
    fun cancelSend(key: String, removeFromPc: Boolean) = act {
        val pc = tasksOf(key).firstOrNull()?.let { pcOf(it.pcRule) }
        val batchId = store.batchId(key)
        val names = tasksOf(key).map { it.fileName }
        stopSending(key)
        sends.remove(key)
        if (removeFromPc && batchId != null && pc != null) {
            store.setBatchId(key, null)
            scope.launch { pcClient.removeFromPc(pc, batchId, names) }
        }
        publish()
    }

    fun submitPassword(key: String, password: String) = act {
        if (password.isBlank()) return@act
        engine.updatePcRuleForTasks(tasksOf(key).map { it.taskId }) { it.copy(archivePassword = password) }
        pendingExtract[key] = password
        stopSending(key)
        send(key)
    }

    // ------------------------------------------------------------------ PCs

    fun refreshPcs() {
        scope.launch {
            allPcs().map { pc -> async { pc to pcClient.checkPcStatus(pc) } }.awaitAll().forEach { (pc, result) ->
                online[pc.id] = result.isSuccess
                if (pc.transport == TransportMode.USB) usbPcName = result.getOrNull() ?: usbPcName
            }
            publish()
        }
    }

    fun addPcFromQr(raw: String) {
        val scanned = runCatching { PcPairingConfig.fromQrJson(raw) }.getOrNull() ?: return say("That is not a Tessura pairing code.")
        scope.launch {
            val cfg = pcClient.pair(scanned) // swaps the shared code for this phone's own key
            lanPcs = lanPcs.filter { it.id != cfg.id } + cfg
            store.savePcs(lanPcs)
            // The first PC paired over Wi-Fi becomes the default unless a cable is already working.
            if (lanPcs.size == 1 && online[PcPairingConfig.USB_ID] != true) store.defaultPcId = cfg.id
            say("Paired with ${cfg.pcName}")
            refreshPcs()
        }
    }

    fun forgetPc(id: String) {
        lanPcs = lanPcs.filter { it.id != id }
        store.savePcs(lanPcs)
        if (store.defaultPcId == id) store.defaultPcId = PcPairingConfig.USB_ID
        publish()
    }

    fun setDefaultPc(id: String) {
        store.defaultPcId = id
        publish()
    }

    fun testSpeed(id: String) {
        val pc = allPcs().firstOrNull { it.id == id } ?: return
        _state.update { it.copy(speedNote = "Timing ${pc.pcName}…") }
        scope.launch {
            val note = pcClient.measureSendSpeed(pc).fold(
                onSuccess = { m ->
                    val secs = (10 * 1024 / m.megabytesPerSec.coerceAtLeast(0.1)).toLong()
                    "${pc.pcName}: ${String.format(java.util.Locale.US, "%.1f", m.megabytesPerSec)} MB/s. 10 GB takes about ${fmtDuration(secs)}."
                },
                onFailure = { "${pc.pcName} did not answer." }
            )
            _state.update { it.copy(speedNote = note) }
        }
    }

    // ------------------------------------------------------------------ settings

    fun setMove(v: Boolean) { store.moveByDefault = v; publish() }
    fun setAutoExtract(v: Boolean) { store.autoExtract = v; publish() }
    fun setConnections(v: Int) { store.connections = v; publish() }
    fun setSpeedLimitMb(v: Int) { store.speedLimitMb = v; publish() }
    fun setWifiOnly(v: Boolean) = act { store.wifiOnly = v; engine.pump(); publish() }
    fun setSounds(v: Boolean) { store.sounds = v; if (v) sounds.play(ok = true, force = true); publish() }
    fun setNotify(kind: NotifyKind, v: Boolean) { store.setNotifyKind(kind, v); publish() }

    /** Public Downloads/Tessura where Android lets an app write there by path; the app's own folder otherwise. */
    private fun pickDownloadDir(): File {
        val own = File(app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: app.filesDir, "Tessura")
        if (Build.VERSION.SDK_INT < 30) return own.also { it.mkdirs() }
        val shared = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Tessura")
        val writable = runCatching {
            shared.mkdirs()
            val probe = File(shared, ".tessura-write-test")
            probe.writeText("ok")
            probe.delete()
        }.getOrDefault(false)
        return if (writable) shared else own.also { it.mkdirs() }
    }

    /** Two short sounds, off unless switched on in Settings. */
    private inner class Sounds(context: Context) {
        private val pool = SoundPool.Builder()
            .setMaxStreams(1)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .build()
        private val success = pool.load(context, R.raw.snd_success, 1)
        private val error = pool.load(context, R.raw.snd_error, 1)

        fun play(ok: Boolean, force: Boolean = false) {
            if (force || store.sounds) pool.play(if (ok) success else error, 0.6f, 0.6f, 1, 0, 1f)
        }
    }

    companion object {
        private const val RETRY_MS = 5000L
        private const val SPACE_RETRY_MS = 60_000L
        private const val RESEND_MS = 3000L

        const val REPO = "Vuks1n/tessura"
        const val REPO_URL = "https://github.com/Vuks1n/tessura"
        const val MADE_BY = "Vuks1n"

        @Volatile private var instance: TessuraCore? = null

        fun get(context: Context): TessuraCore =
            instance ?: synchronized(this) {
                instance ?: TessuraCore(context.applicationContext).also { instance = it }
            }
    }
}
