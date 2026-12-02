package com.tessura.mobile.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.tessura.mobile.core.AppState
import com.tessura.mobile.core.ItemUi
import com.tessura.mobile.core.Stage
import com.tessura.mobile.core.TessuraCore
import com.tessura.mobile.core.fmtBytes
import com.tessura.mobile.core.fmtDuration
import com.tessura.mobile.core.percent
import com.tessura.mobile.engine.DownloadStatus
import com.tessura.mobile.engine.FileKind
import com.tessura.mobile.ui.theme.Bad
import com.tessura.mobile.ui.theme.Bar
import com.tessura.mobile.ui.theme.EaseMove
import com.tessura.mobile.ui.theme.EaseOut
import com.tessura.mobile.ui.theme.Ink
import com.tessura.mobile.ui.theme.InkTop
import com.tessura.mobile.ui.theme.Line
import com.tessura.mobile.ui.theme.Ok
import com.tessura.mobile.ui.theme.Paper
import com.tessura.mobile.ui.theme.PaperInk
import com.tessura.mobile.ui.theme.TextMuted
import com.tessura.mobile.ui.theme.TextPrimary
import com.tessura.mobile.ui.theme.TextSecondary
import com.tessura.mobile.ui.theme.Type
import com.tessura.mobile.ui.theme.Warn
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private enum class Panel { NONE, ADD, FOLDERS, DETAIL, MOVE }

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TessuraMainScreen(sharedText: String?) {
    // (the pager that lets you swipe between sections is still marked experimental in this Compose version)
    val context = LocalContext.current
    val core = remember { TessuraCore.get(context) }
    val state by core.state.collectAsState()

    // The three sections sit side by side: swipe between them, or tap the bar. 0 Downloads, 1 PCs, 2 Settings
    val pager = rememberPagerState(initialPage = 0) { 3 }
    val scope = rememberCoroutineScope()
    val tab = pager.currentPage
    val goTo: (Int) -> Unit = { page -> scope.launch { pager.animateScrollToPage(page) } }
    var queueId by rememberSaveable { mutableStateOf<String?>(null) } // the queue being edited, if any
    var panel by remember { mutableStateOf(Panel.NONE) }
    var detailKey by remember { mutableStateOf<String?>(null) }
    var moveKeys by remember { mutableStateOf(emptyList<String>()) }
    var addText by remember { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(0) }         // 0 All, 1 Active, 2 Done, 3 On PC
    var kind by remember { mutableStateOf<FileKind?>(null) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var picking by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf(emptySet<String>()) }
    var deleteKeys by remember { mutableStateOf<List<String>?>(null) }
    var showQr by remember { mutableStateOf(false) }

    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val camPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) showQr = true }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        core.refreshPcs()
    }
    // A link shared from the browser opens the Add sheet with it already pasted.
    LaunchedEffect(sharedText) {
        if (!sharedText.isNullOrBlank()) {
            addText = sharedText
            panel = Panel.ADD
        }
    }
    val scanQr: () -> Unit = {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            showQr = true
        } else {
            camPerm.launch(Manifest.permission.CAMERA)
        }
    }

    BackHandler(enabled = picking || queueId != null || tab != 0 || searching) {
        when {
            picking -> { picking = false; picked = emptySet() }
            searching -> { searching = false; query = "" }
            queueId != null -> queueId = null
            else -> goTo(0)
        }
    }

    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to InkTop, 0.44f to Ink, 1f to Ink))) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (queueId != null) {
                    QueuePage(state, core, queueId.orEmpty(), onBack = { queueId = null })
                } else HorizontalPager(state = pager, modifier = Modifier.fillMaxSize(), userScrollEnabled = !picking && !searching) { shown ->
                    when (shown) {
                        0 -> DownloadsPage(
                            state = state, filter = filter, onFilter = { filter = it }, kind = kind, onClearKind = { kind = null },
                            searching = searching, query = query, onQuery = { query = it },
                            onSearch = { searching = !searching; if (!searching) query = "" },
                            picking = picking, picked = picked,
                            onPickMode = { picking = !picking; picked = emptySet() },
                            onFolders = { panel = Panel.FOLDERS },
                            onRow = { item ->
                                if (picking) picked = if (item.key in picked) picked - item.key else picked + item.key
                                else { detailKey = item.key; panel = Panel.DETAIL }
                            },
                            onPause = { core.pause(it) }, onResume = { core.resume(it) }, onSend = { core.send(it) }
                        )
                        1 -> PcsPage(state, core, onScan = scanQr)
                        else -> SettingsPage(state, core)
                    }
                }
                AddButton(
                    visible = tab == 0 && queueId == null && !picking,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = 18.dp),
                    onClick = { addText = ""; panel = Panel.ADD }
                )
                SnackBar(state, core, Modifier.align(Alignment.BottomCenter))
            }
            if (picking) {
                val sendable = state.items.filter { it.key in picked && it.stage == Stage.ON_PHONE }.map { it.key }
                PickBar(
                    count = sendable.size, any = picked.isNotEmpty(),
                    onSend = { core.sendAll(sendable); picking = false; picked = emptySet(); goTo(1) },
                    onQueue = { moveKeys = picked.toList(); panel = Panel.MOVE },
                    onDelete = { deleteKeys = picked.toList() }
                )
            } else {
                BottomBar(position = { pager.currentPage + pager.currentPageOffsetFraction }, selected = tab) { goTo(it); queueId = null }
            }
        }

        Sheet(panel == Panel.ADD, { panel = Panel.NONE }) {
            AddSheet(state, core, addText) { panel = Panel.NONE }
        }
        Sheet(panel == Panel.FOLDERS, { panel = Panel.NONE }) {
            FoldersSheet(
                state, kind,
                onKind = { kind = it; panel = Panel.NONE },
                onQueue = { queueId = it; panel = Panel.NONE },
                onNew = { queueId = core.newQueue(); panel = Panel.NONE }
            )
        }
        // Keep showing the entry while the sheet slides away, even after it left the list.
        val detail = state.items.firstOrNull { it.key == detailKey }
        Sheet(panel == Panel.DETAIL && detail != null, { panel = Panel.NONE }) {
            if (detail != null) {
                DetailSheet(
                    detail, state, core,
                    onMove = { moveKeys = listOf(detail.key); panel = Panel.MOVE },
                    onDelete = { deleteKeys = listOf(detail.key) },
                    onClose = { panel = Panel.NONE }
                )
            }
        }
        Sheet(panel == Panel.MOVE, { panel = Panel.NONE }) {
            MoveSheet(state) { id ->
                core.moveToQueue(moveKeys, id)
                panel = Panel.NONE
                picking = false
                picked = emptySet()
            }
        }

        val doomed = deleteKeys
        if (doomed != null) {
            AlertDialog(
                onDismissRequest = { deleteKeys = null },
                title = { Text(if (doomed.size == 1) "Delete this download?" else "Delete ${doomed.size} downloads?") },
                text = { Text("Take it off the list only, or also delete the file from this phone. A file that was deleted cannot be brought back.") },
                confirmButton = {
                    TextBtn("Delete from phone", {
                        core.remove(doomed, deleteFiles = true)
                        deleteKeys = null; panel = Panel.NONE; picking = false; picked = emptySet()
                    }, color = Bad)
                },
                dismissButton = {
                    TextBtn("Only take off the list", {
                        core.remove(doomed, deleteFiles = false)
                        deleteKeys = null; panel = Panel.NONE; picking = false; picked = emptySet()
                    })
                }
            )
        }
        if (showQr) {
            QrScannerDialog(onQrScanned = { core.addPcFromQr(it); showQr = false }, onDismiss = { showQr = false })
        }
    }
}

// ---------------------------------------------------------------------------
// Downloads
// ---------------------------------------------------------------------------

@Composable
private fun DownloadsPage(
    state: AppState, filter: Int, onFilter: (Int) -> Unit, kind: FileKind?, onClearKind: () -> Unit,
    searching: Boolean, query: String, onQuery: (String) -> Unit, onSearch: () -> Unit,
    picking: Boolean, picked: Set<String>, onPickMode: () -> Unit, onFolders: () -> Unit,
    onRow: (ItemUi) -> Unit, onPause: (String) -> Unit, onResume: (String) -> Unit, onSend: (String) -> Unit
) {
    val inKind = state.items.filter { (kind == null || it.kind == kind) && (query.isBlank() || it.name.contains(query.trim(), ignoreCase = true)) }
    val counts = listOf(inKind.size, inKind.count { it.stage.active }, inKind.count { it.stage == Stage.ON_PHONE }, inKind.count { it.stage == Stage.ON_PC })
    val shown = when (filter) {
        1 -> inKind.filter { it.stage.active }
        2 -> inKind.filter { it.stage == Stage.ON_PHONE }
        3 -> inKind.filter { it.stage == Stage.ON_PC }
        else -> inKind
    }
    val speed = state.items.filter { it.stage == Stage.DOWNLOADING }.sumOf { it.speed }

    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
            if (searching) {
                Field(query, onQuery, "Find a download", Modifier.weight(1f))
            } else {
                Text(if (picking) "${picked.size} picked" else kind?.label ?: "Downloads", style = Type.title, maxLines = 1, modifier = Modifier.weight(1f))
                if (!picking && speed > 0) {
                    Icon(Icons.Outlined.FileDownload, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(14.dp))
                    Text(" ${fmtBytes(speed)}/s", style = Type.meta, modifier = Modifier.padding(end = 8.dp))
                }
            }
            if (!picking) IconBtn(if (searching) Icons.Outlined.Close else Icons.Outlined.Search, if (searching) "Close search" else "Search", onSearch)
            IconBtn(Icons.Outlined.CheckBox, if (picking) "Stop picking" else "Pick several", onPickMode, on = picking)
        }
        TabStrip(
            labels = listOf("All", "Active", "Done", "On PC"), counts = counts, selected = filter, onSelect = onFilter,
            trailing = {
                if (kind != null) TextBtn("All folders", onClearKind)
                IconBtn(Icons.Outlined.Folder, "Folders and queues", onFolders, tint = if (kind != null) TextPrimary else TextSecondary)
            }
        )
        if (shown.isEmpty()) {
            EmptyNote(
                when {
                    state.items.isEmpty() -> "Nothing here yet" to "Tap + and paste one link or a whole list. Games in parts, videos, apps, anything."
                    query.isNotBlank() -> "Nothing is called \"${query.trim()}\"" to "Check the spelling, or close the search to see everything."
                    filter == 1 -> "Nothing is running" to "Downloads and transfers show up here while they are busy."
                    filter == 2 -> "Nothing is waiting on this phone" to "Finished downloads that have not gone to a PC yet land here."
                    filter == 3 -> "Nothing has reached a PC yet" to "Send a finished download and it will be listed here."
                    else -> "This folder is empty" to "Pick another folder, or tap All folders."
                }
            )
        } else {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp)) {
                items(shown, key = { it.key }) { item ->
                    ItemRow(
                        item, picking, item.key in picked,
                        onClick = { onRow(item) },
                        onPause = { onPause(item.key) }, onResume = { onResume(item.key) }, onSend = { onSend(item.key) }
                    )
                }
            }
        }
    }
}

@Composable
fun EmptyNote(text: Pair<String, String>) {
    Column(Modifier.fillMaxWidth().padding(top = 56.dp, end = 32.dp)) {
        Text(text.first, style = Type.sheetTitle)
        Spacer(Modifier.height(6.dp))
        Text(text.second, style = Type.meta.copy(fontSize = Type.label.fontSize, lineHeight = Type.label.fontSize * 1.45f))
    }
}

/** Text tabs with a line under the chosen one that glides to wherever you tap. */
@Composable
private fun TabStrip(labels: List<String>, counts: List<Int>, selected: Int, onSelect: (Int) -> Unit, trailing: @Composable () -> Unit) {
    val spots = remember { mutableStateMapOf<Int, Pair<Float, Float>>() } // tab -> (left edge, width) in pixels
    val spot = spots[selected] ?: (0f to 0f)
    val left by animateFloatAsState(spot.first, tween(400, easing = EaseMove), label = "tab-left")
    val width by animateFloatAsState(spot.second, tween(400, easing = EaseMove), label = "tab-width")
    val density = LocalDensity.current
    Box(Modifier.fillMaxWidth().drawBehind { drawLine(Line, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx()) }) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            labels.forEachIndexed { i, label ->
                Row(
                    Modifier
                        .onGloballyPositioned { spots[i] = it.positionInParent().x to it.size.width.toFloat() }
                        .clickable(role = Role.Tab) { onSelect(i) }
                        .padding(vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(label, style = Type.tab.copy(color = if (i == selected) TextPrimary else TextMuted))
                    Text(" ${counts[i]}", style = Type.meta.copy(color = TextMuted, fontSize = Type.tag.fontSize * 1.1f))
                }
                Spacer(Modifier.width(20.dp))
            }
            Spacer(Modifier.weight(1f))
            trailing()
        }
        Box(
            Modifier
                .align(Alignment.BottomStart)
                .offset { IntOffset(left.roundToInt(), 0) }
                .width(with(density) { width.toDp() })
                .height(2.dp)
                .background(TextPrimary)
        )
    }
}

/** What the grey line under a download's name says, with the part that matters in colour. */
internal fun metaOf(i: ItemUi): AnnotatedString {
    fun plain(text: String) = AnnotatedString(text)
    fun toned(text: String, color: Color, rest: String = "") = buildAnnotatedString {
        withStyle(SpanStyle(color = color)) { append(text) }
        append(rest)
    }
    val size = fmtBytes(i.totalBytes)
    val what = if (i.isSet) "${i.parts.size} parts · $size" else size
    val left = if (i.secondsLeft >= 0) " · ${fmtDuration(i.secondsLeft)} left" else ""
    return when (i.stage) {
        Stage.ADDING -> plain("Looking at the link…")
        Stage.MAKING_ROOM -> plain("Making room on this phone · $size")
        Stage.WAITING -> toned(if (i.queueId == "main") i.detail else "${i.queueName} · ${i.detail.replaceFirstChar { it.lowercase() }}", Warn, if (i.totalBytes > 0) " · $size" else "")
        Stage.DOWNLOADING -> {
            val pct = percent(i.downloadedBytes, i.totalBytes)
            if (i.isSet) {
                val now = i.parts.firstOrNull { it.status == DownloadStatus.DOWNLOADING }?.number ?: (i.parts.count { it.status == DownloadStatus.COMPLETED } + 1)
                plain("Part $now of ${i.parts.size} · $pct%$left")
            } else {
                plain("$pct% of $size$left")
            }
        }
        Stage.CHECKING -> plain("Checking the file…")
        Stage.PAUSED -> plain("Paused at ${percent(i.downloadedBytes, i.totalBytes)}% · $size")
        Stage.LINK_EXPIRED -> toned("The link expired.", Warn, " Open it to paste a new one.")
        Stage.DOWNLOAD_FAILED -> toned(i.detail.ifEmpty { "The download stopped." }, Bad)
        Stage.ON_PHONE -> plain(what)
        Stage.SEND_QUEUED -> if (i.detail.isEmpty()) plain("Waiting to go to ${i.pcName}") else toned(i.detail, Warn)
        Stage.SENDING -> {
            val s = i.send
            val speed = if (s != null && s.speedBps > 0) " · ${fmtBytes(s.speedBps)}/s" else ""
            if (i.isSet) plain("Sending part ${(s?.verified?.size ?: 0) + 1} of ${i.parts.size}$speed") else plain("Sending to ${i.pcName}$speed")
        }
        Stage.SEND_PAUSED -> plain("Sending paused · $what")
        Stage.PC_LOST -> toned("Looking for ${i.pcName}…", Warn, " It continues by itself.")
        Stage.UNPACKING -> plain(if (i.isArchive) "${i.pcName} is unpacking it" else "${i.pcName} is saving it")
        Stage.PART_FAILED -> toned(i.detail.ifEmpty { "A part arrived damaged." }, Bad)
        Stage.NEEDS_PASSWORD -> toned(i.detail.ifEmpty { "Needs its password." }, Warn, " Open it to type it.")
        Stage.ERROR -> toned(i.detail.ifEmpty { "The PC could not take it." }, Bad)
        Stage.ON_PC -> toned("On ${i.onPcName.ifEmpty { "the PC" }}", Ok, " · $what")
    }
}

/** One tile per part: empty, filling, on this phone (white) or on the PC (green). */
internal fun tilesOf(i: ItemUi): List<Tile> = i.parts.map { p ->
    val send = i.send
    when {
        i.stage == Stage.ON_PC -> Tile(1f, TileOnPc)
        send != null && p.name in send.verified -> Tile(1f, TileOnPc)
        send != null && p.name == send.current && send.currentTotal > 0 -> Tile(send.currentSent.toFloat() / send.currentTotal, TileOnPc)
        p.status == DownloadStatus.COMPLETED -> Tile(1f, TileOnPhone)
        p.total > 0 && p.downloaded > 0 -> Tile(p.downloaded.toFloat() / p.total, TileOnPhone)
        else -> Tile(0f, null)
    }
}

@Composable
fun ItemRow(
    item: ItemUi, picking: Boolean, selected: Boolean, onClick: () -> Unit,
    onPause: () -> Unit, onResume: () -> Unit, onSend: () -> Unit
) {
    val busy = item.stage == Stage.ADDING || item.stage == Stage.MAKING_ROOM || item.stage == Stage.CHECKING || item.stage == Stage.UNPACKING
    val send = item.send
    val fraction = when {
        item.isSet -> null
        item.stage == Stage.DOWNLOADING || item.stage == Stage.PAUSED -> item.fraction
        item.stage == Stage.SENDING && send != null && send.currentTotal > 0 -> send.currentSent.toFloat() / send.currentTotal
        else -> null
    }
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 13.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(46.dp).align(Alignment.Top).padding(top = 3.dp)) {
                if (picking) {
                    Box(
                        Modifier.size(22.dp).clip(RoundedCornerShape(7.dp))
                            .background(if (selected) Paper else Color.Transparent)
                            .border(1.5.dp, if (selected) Paper else TextMuted, RoundedCornerShape(7.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        if (selected) Icon(Icons.Outlined.Check, contentDescription = "Picked", tint = PaperInk, modifier = Modifier.size(15.dp))
                    }
                } else {
                    Text(item.ext, style = Type.tag)
                }
            }
            Column(Modifier.weight(1f)) {
                Text(item.name, style = Type.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(metaOf(item), style = Type.meta, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (item.isSet) Tiles(tilesOf(item), Modifier.padding(top = 8.dp))
            }
            if (!picking) {
                Spacer(Modifier.width(12.dp))
                when (item.stage) {
                    Stage.ADDING, Stage.MAKING_ROOM, Stage.DOWNLOADING, Stage.CHECKING, Stage.SENDING, Stage.SEND_QUEUED ->
                        GlassIcon(Icons.Outlined.Pause, "Pause ${item.name}", onPause)
                    Stage.PAUSED, Stage.DOWNLOAD_FAILED, Stage.SEND_PAUSED, Stage.PC_LOST, Stage.PART_FAILED, Stage.ERROR ->
                        GlassIcon(Icons.Outlined.PlayArrow, "Continue ${item.name}", onResume)
                    Stage.ON_PHONE -> GlassButton(onSend, padding = 12.dp, label = "Send ${item.name} to the PC") {
                        Icon(Icons.AutoMirrored.Outlined.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("Send")
                    }
                    Stage.LINK_EXPIRED, Stage.NEEDS_PASSWORD -> GlassButton(onClick, padding = 12.dp) { Text("Fix") }
                    Stage.ON_PC -> StateMark(Icons.Outlined.Check, Ok)
                    Stage.WAITING -> StateMark(Icons.Outlined.Schedule, TextMuted)
                    Stage.UNPACKING -> Spacer(Modifier.width(40.dp))
                }
            }
        }
        Underline(fraction, busy, color = if (item.stage == Stage.SENDING) TileOnPc else Paper)
    }
}

@Composable
private fun StateMark(icon: ImageVector, tint: Color) {
    Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
    }
}

// ---------------------------------------------------------------------------
// Bars along the bottom
// ---------------------------------------------------------------------------

@Composable
private fun BottomBar(position: () -> Float, selected: Int, onTab: (Int) -> Unit) {
    val entries = listOf(
        Icons.Outlined.FileDownload to "Downloads",
        Icons.Outlined.Computer to "PCs",
        Icons.Outlined.Settings to "Settings"
    )
    BoxWithConstraints(
        Modifier.fillMaxWidth().height(64.dp).background(Bar)
            .drawBehind { drawLine(Line, Offset.Zero, Offset(size.width, 0f), 1.dp.toPx()) }
    ) {
        val slotPx = constraints.maxWidth.toFloat() / entries.size
        Row(Modifier.fillMaxSize()) {
            entries.forEachIndexed { i, (icon, label) ->
                val color = if (i == selected) TextPrimary else TextMuted
                Column(
                    Modifier.weight(1f).fillMaxSize().clickable(role = Role.Tab) { onTab(i) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(22.dp))
                    Text(label, style = Type.nav.copy(color = color))
                }
            }
        }
        // the line follows your finger while you swipe between sections
        Box(Modifier.offset { IntOffset((slotPx * position() + slotPx / 2 - 20.dp.toPx()).roundToInt(), 0) }.width(40.dp).height(2.dp).background(TextPrimary))
    }
}

/** Replaces the bottom bar while picking: what to do with everything that is picked. */
@Composable
private fun PickBar(count: Int, any: Boolean, onSend: () -> Unit, onQueue: () -> Unit, onDelete: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(64.dp).background(Bar)
            .drawBehind { drawLine(Line, Offset.Zero, Offset(size.width, 0f), 1.dp.toPx()) }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        GlassButton(onSend, Modifier.weight(1f), primary = true, enabled = count > 0, height = 44.dp) {
            Icon(Icons.AutoMirrored.Outlined.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(if (count > 0) "Send $count to PC" else "Pick finished downloads")
        }
        if (any) {
            IconBtn(Icons.Outlined.Schedule, "Move to a queue", onQueue)
            IconBtn(Icons.Outlined.Delete, "Delete", onDelete, tint = Bad)
        }
    }
}

/** The one glass button that floats: add links. Only on the downloads list. */
@Composable
private fun AddButton(visible: Boolean, modifier: Modifier, onClick: () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(tween(200)) + scaleIn(tween(200, easing = EaseOut), initialScale = 0.95f),
        exit = fadeOut(tween(150)) + scaleOut(tween(150), targetScale = 0.95f)
    ) {
        GlassIcon(Icons.Outlined.Add, "Add links", onClick, size = 56.dp, primary = true)
    }
}

/** A short message that leaves by itself after four seconds. */
@Composable
private fun SnackBar(state: AppState, core: TessuraCore, modifier: Modifier) {
    val snack = state.snack
    LaunchedEffect(snack?.id) {
        if (snack != null) {
            delay(4000)
            core.clearSnack()
        }
    }
    AnimatedVisibility(
        visible = snack != null,
        modifier = modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
        enter = fadeIn(tween(300)) + slideInVertically(tween(300, easing = EaseOut)) { it / 2 },
        exit = fadeOut(tween(150)) + slideOutVertically(tween(150)) { it / 2 }
    ) {
        Row(
            Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(12.dp)).background(Paper).padding(start = 16.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(snack?.text.orEmpty(), style = Type.label.copy(color = PaperInk), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (snack?.undo == true) TextBtn("Undo", { core.undoAdd() }, color = PaperInk)
        }
    }
}
