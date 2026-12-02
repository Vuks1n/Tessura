package com.tessura.mobile.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.tessura.mobile.data.NotifyKind
import com.tessura.mobile.engine.DownloadStatus
import com.tessura.mobile.engine.LinkParser
import com.tessura.mobile.engine.TransportMode
import com.tessura.mobile.ui.theme.*
import kotlinx.coroutines.delay
import java.util.Calendar

// ---------------------------------------------------------------------------
// small shared pieces
// ---------------------------------------------------------------------------

/** "Sending **part 03** of 6": the starred words are the bright ones. */
private fun rich(text: String): AnnotatedString = buildAnnotatedString {
    text.split("**").forEachIndexed { i, s ->
        if (i % 2 == 1) withStyle(SpanStyle(color = Color.White, fontWeight = FontWeight.SemiBold)) { append(s) } else append(s)
    }
}

private enum class Btn { SOLID, OUTLINE, GHOST, DANGER }

@Composable
private fun PillButton(label: String, kind: Btn = Btn.OUTLINE, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val bg = if (kind == Btn.SOLID) Paper else Color.White.copy(alpha = 0.02f)
    val fg = when (kind) {
        Btn.SOLID -> Ink
        Btn.GHOST -> TextSecondary
        Btn.DANGER -> Bad
        Btn.OUTLINE -> TextPrimary
    }
    val edge = when (kind) {
        Btn.OUTLINE -> LineStrong
        Btn.DANGER -> Bad.copy(alpha = 0.4f)
        else -> Color.Transparent
    }
    Box(
        modifier
            .heightIn(min = 44.dp)
            .clip(CircleShape)
            .background(if (kind == Btn.GHOST) Color.Transparent else bg.copy(alpha = bg.alpha * if (enabled) 1f else 0.4f))
            .border(1.dp, edge, CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = fg, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun Dot(color: Color) = Box(Modifier.size(7.dp).clip(CircleShape).background(color))

@Composable
private fun MiniTiles(g: GroupUi) {
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        tilesOf(g).take(8).forEach { t ->
            val c = when (t.kind) {
                TileKind.BAD -> Bad
                TileKind.FREED -> Ok
                TileKind.EXPIRED -> Warn
                else -> if (t.fill >= 0.99f) Paper else Color.White.copy(alpha = 0.14f + 0.5f * t.fill)
            }
            Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.5.dp)).background(c))
        }
    }
}

private fun partNo(n: Int) = n.toString().padStart(2, '0')

private fun stageLabel(g: GroupUi): String = when (g.stage) {
    Stage.DOWNLOADING -> "Downloading · ${percent(g.downloadedBytes, g.totalBytes)}%"
    Stage.PAUSED -> "Paused"
    Stage.LINK_EXPIRED -> "Link expired"
    Stage.DOWNLOAD_FAILED -> "Download stopped"
    Stage.READY -> "Ready to send"
    Stage.QUEUED -> "Waiting its turn"
    Stage.SENDING -> "Sending"
    Stage.SEND_PAUSED -> "Paused"
    Stage.LOST -> "Looking for the PC"
    Stage.UNPACKING -> "Unpacking on the PC"
    Stage.PART_FAILED -> "A part broke"
    Stage.NEEDS_PASSWORD -> "Needs password"
    Stage.DONE -> "On your PC"
    Stage.ERROR -> "Problem"
}

// ---------------------------------------------------------------------------
// root
// ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TessuraMainScreen(viewModel: TessuraViewModel, initialSharedUrl: String?) {
    val ui by viewModel.ui.collectAsState()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    var tab by rememberSaveable { mutableStateOf(0) }
    var addText by rememberSaveable { mutableStateOf(initialSharedUrl) } // non-null = the Add links sheet is open
    var selectedKey by rememberSaveable { mutableStateOf<String?>(null) }
    var cancelKey by remember { mutableStateOf<String?>(null) }
    var pickPcFor by remember { mutableStateOf<String?>(null) }
    var showQr by remember { mutableStateOf(false) }
    var swellUntil by remember { mutableStateOf(0L) }
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(500)
            value = System.currentTimeMillis()
        }
    }

    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val camPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) showQr = true }
    val pair: () -> Unit = {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            showQr = true
        } else {
            camPerm.launch(Manifest.permission.CAMERA)
        }
    }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        while (true) { // keep the "which PCs are reachable" dots honest while the app is open
            viewModel.refreshPcs()
            delay(15_000)
        }
    }
    LaunchedEffect(ui.message) {
        if (ui.message.isNotEmpty()) {
            delay(3200)
            viewModel.consumeMessage()
        }
    }

    // Clipboard catch: a copied link is offered the moment the app comes to the front.
    val focused = LocalWindowInfo.current.isWindowFocused
    var clipLink by remember { mutableStateOf<String?>(null) }
    var dismissedClip by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(focused, ui.groups.size) {
        if (focused) {
            clipLink = clipboard.getText()?.text?.let { LinkParser.extractUrls(it).firstOrNull() }
                ?.takeIf { it != dismissedClip && !viewModel.knowsUrl(it) }
        }
    }

    val group = ui.groups.firstOrNull { it.key == selectedKey }
        ?: ui.groups.firstOrNull { it.stage != Stage.DONE }
        ?: ui.groups.firstOrNull()
    val defaultPc = ui.pcs.firstOrNull { it.config.id == ui.defaultPcId }
    val level = when {
        now < swellUntil -> 1.7f
        tab == 0 && group?.stage == Stage.LOST -> 0.35f
        else -> 1f
    }

    Box(Modifier.fillMaxSize().background(Ink)) {
        Rays(level)
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Tessura", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Row(
                    Modifier.clip(CircleShape).border(1.dp, LineStrong, CircleShape).clickable { tab = 1 }.padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Dot(if (defaultPc?.online == true) Ok else TextMuted)
                    Text(
                        defaultPc?.let { if (it.online) it.config.pcName else "No PC yet" } ?: "No PC yet",
                        color = TextPrimary, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 150.dp)
                    )
                }
            }

            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (tab) {
                    0 -> TransfersTab(
                        ui = ui, group = group, now = now, clipLink = clipLink, vm = viewModel,
                        onAdd = { addText = it },
                        onDismissClip = { dismissedClip = clipLink.orEmpty(); clipLink = null },
                        onSelect = { selectedKey = it },
                        onCancel = { cancelKey = it },
                        onPickPc = { pickPcFor = it },
                        onImpact = { swellUntil = System.currentTimeMillis() + 1200 },
                        onPair = pair,
                        readClipboard = { clipboard.getText()?.text.orEmpty() }
                    )
                    1 -> PcsTab(ui, viewModel, pair)
                    else -> SettingsTab(ui, viewModel)
                }
                if (ui.message.isNotEmpty()) {
                    Text(
                        ui.message, color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp).clip(RoundedCornerShape(12.dp)).background(Paper).padding(horizontal = 14.dp, vertical = 10.dp)
                    )
                }
            }

            // bottom bar: three places and the always-there "+"
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp).height(56.dp)
                    .clip(CircleShape).background(Color(0xF012151C)).border(1.dp, LineStrong, CircleShape).padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                listOf("Transfers", "PCs").forEachIndexed { i, label -> NavItem(label, tab == i, Modifier.weight(1f)) { tab = i } }
                Box(
                    Modifier.padding(horizontal = 6.dp).size(44.dp).clip(CircleShape).background(Paper).clickable { addText = "" },
                    contentAlignment = Alignment.Center
                ) { Text("+", color = Ink, fontSize = 24.sp) }
                NavItem("Settings", tab == 2, Modifier.weight(1f)) { tab = 2 }
            }
        }
    }

    addText?.let { initial ->
        ModalBottomSheet(onDismissRequest = { addText = null }, containerColor = Panel) {
            AddLinksSheet(ui, initial, viewModel, readClipboard = { clipboard.getText()?.text.orEmpty() }) { addText = null }
        }
    }
    ui.groups.firstOrNull { it.key == cancelKey }?.let { g ->
        ModalBottomSheet(onDismissRequest = { cancelKey = null }, containerColor = Panel) {
            CancelSheet(g, ui.pcs.firstOrNull { it.config.id == g.pcId }?.config?.pcName ?: "the PC", viewModel) { cancelKey = null }
        }
    }
    pickPcFor?.let { key ->
        ModalBottomSheet(onDismissRequest = { pickPcFor = null }, containerColor = Panel) {
            Column(Modifier.padding(horizontal = 18.dp).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Send to which PC?", color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                ui.pcs.forEach { pc ->
                    PcCard(pc, tag = if (pc.online) "Send here" else "Offline", tagSolid = pc.online) {
                        viewModel.setGroupPc(key, pc.config.id)
                        pickPcFor = null
                    }
                }
            }
        }
    }
    if (showQr) {
        QrScannerDialog(onQrScanned = { viewModel.addPcFromQr(it); showQr = false }, onDismiss = { showQr = false })
    }
}

@Composable
private fun NavItem(label: String, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier.height(42.dp).clip(CircleShape).background(if (on) Color(0xFF262A33) else Color.Transparent).clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) { Text(label, color = if (on) Color.White else TextSecondary, fontSize = 13.sp) }
}

// ---------------------------------------------------------------------------
// Transfers
// ---------------------------------------------------------------------------

private class Act(val label: String, val kind: Btn, val run: () -> Unit)
private class Head(val title: String, val stats: List<String>, val acts: List<Act>, val password: Boolean = false)

private fun headFor(
    g: GroupUi, pc: String, now: Long, vm: TessuraViewModel, pasteLink: () -> Unit, cancel: () -> Unit, pickPc: () -> Unit
): Head {
    val s = g.send
    val n = g.parts.size
    val cancelAct = Act("Cancel", Btn.GHOST, cancel)
    fun secsLeft(until: Long) = ((until - now + 999) / 1000).coerceAtLeast(0)
    return when (g.stage) {
        Stage.DOWNLOADING -> {
            val left = if (g.downloadSpeed > 0) fmtDuration((g.totalBytes - g.downloadedBytes) / g.downloadSpeed) + " left" else null
            Head(
                "**${fmtBytes(g.downloadedBytes)}** of ${fmtBytes(g.totalBytes)} downloaded",
                listOfNotNull(if (g.downloadSpeed > 0) "${fmtBytes(g.downloadSpeed)}/s" else null, left, "then ${if (g.move) "moves" else "copies"} to $pc"),
                listOf(Act("Pause", Btn.OUTLINE) { vm.pauseDownloads(g.key) }, cancelAct)
            )
        }
        Stage.PAUSED -> Head(
            "**Paused** at ${percent(g.downloadedBytes, g.totalBytes)}%", listOf("${fmtBytes(g.downloadedBytes)} of ${fmtBytes(g.totalBytes)} is saved"),
            listOf(Act("Resume", Btn.SOLID) { vm.resumeDownloads(g.key) }, cancelAct)
        )
        Stage.LINK_EXPIRED -> {
            val p = g.parts.first { it.status == DownloadStatus.LINK_EXPIRED }
            Head(
                "**Part ${partNo(p.number)}'s link** expired", listOf("${fmtBytes(p.downloaded)} of it is saved", "a fresh link picks up from there"),
                listOf(Act("Paste fresh link", Btn.SOLID, pasteLink), cancelAct)
            )
        }
        Stage.DOWNLOAD_FAILED -> {
            val p = g.parts.first { it.status == DownloadStatus.FAILED }
            Head(
                "**Part ${partNo(p.number)}** stopped downloading", listOf("What it already has is kept"),
                listOf(Act("Try again", Btn.SOLID) { vm.resumeDownloads(g.key) }, cancelAct)
            )
        }
        Stage.READY -> Head(
            "**Ready** to send", listOf("$n ${if (n == 1) "part" else "parts"}", fmtBytes(g.totalBytes)),
            listOf(Act("Send to $pc", Btn.SOLID) { vm.send(g.key) }, Act("Other PC", Btn.OUTLINE, pickPc), cancelAct)
        )
        Stage.QUEUED -> Head(
            "**Waiting** its turn",
            // also where "the PC is out of room" shows while the phone waits for space
            listOf(s?.detail?.takeIf { it.isNotBlank() } ?: "Another game is sending first"),
            listOf(cancelAct)
        )
        Stage.SENDING -> {
            val cur = g.parts.firstOrNull { it.name == s?.current }?.number ?: ((s?.verified?.size ?: 0) + 1).coerceAtMost(n)
            val remaining = g.parts.filter { it.name !in (s?.verified ?: emptySet()) }.sumOf { it.total } - (s?.currentSent ?: 0L)
            val speed = s?.speedBps ?: 0L
            Head(
                "Sending **part ${partNo(cur)}** of $n",
                listOfNotNull(
                    if (speed > 0) "${fmtBytes(speed)}/s" else null,
                    if (speed > 0) fmtDuration(remaining.coerceAtLeast(0L) / speed) + " left" else null,
                    "${s?.verified?.size ?: 0} checked by the PC"
                ),
                listOf(Act("Pause", Btn.OUTLINE) { vm.pauseSend(g.key) }, cancelAct)
            )
        }
        Stage.SEND_PAUSED -> Head(
            "**Paused**", listOf("${s?.verified?.size ?: 0} of $n parts are on $pc"),
            listOf(Act("Resume", Btn.SOLID) { vm.send(g.key) }, cancelAct)
        )
        Stage.LOST -> {
            val cur = g.parts.firstOrNull { it.name == s?.current }
            Head(
                "Lost **$pc**",
                listOfNotNull(
                    cur?.let { "Part ${partNo(it.number)} is safe at ${percent(s?.currentSent ?: 0L, s?.currentTotal ?: 0L)}%" } ?: "Everything is safe on this phone",
                    s?.retryAt?.takeIf { it > 0 }?.let { "trying again in ${secsLeft(it)} s" }
                ),
                listOf(Act("Try now", Btn.SOLID) { vm.retryNow(g.key) }, Act("Send to another PC", Btn.OUTLINE, pickPc))
            )
        }
        Stage.UNPACKING -> Head(
            "**On your PC**, unpacking",
            listOf(if (g.move) "Your phone keeps its copies until the PC says OK" else "$pc is extracting it now"), emptyList()
        )
        Stage.PART_FAILED -> {
            val bad = g.parts.filter { it.name in (s?.corrupt ?: emptyList()) }
            val title = if (bad.size == 1) "**Part ${partNo(bad.first().number)}** arrived broken" else "**${bad.size.coerceAtLeast(1)} parts** arrived broken"
            val auto = s?.autoResendAt ?: 0L
            if (auto > 0) Head(
                title, listOf("Your phone still has its copy", "sending it again in ${secsLeft(auto)} s"),
                listOf(Act("Send now", Btn.SOLID) { vm.retryNow(g.key) }, Act("Not now", Btn.GHOST) { vm.holdResend(g.key) })
            ) else Head(
                title, listOf(s?.detail?.ifEmpty { null } ?: "Nothing was deleted from your phone"),
                listOf(Act("Send it again", Btn.SOLID) { vm.send(g.key) }, cancelAct)
            )
        }
        Stage.NEEDS_PASSWORD -> Head(
            "This game needs **its password**", listOf(s?.detail?.ifEmpty { null } ?: "It is used for ${g.name} only"), emptyList(), password = true
        )
        Stage.DONE -> {
            val freed = s?.freedBytes ?: 0L
            val gone = g.parts.none { it.onPhone }
            Head(
                when {
                    freed > 0 -> "Freed **${fmtBytes(freed)}** on this phone"
                    gone -> "**On your PC**, gone from this phone"
                    else -> "**On your PC** and safe"
                },
                listOf(if (gone) "$pc has all $n ${if (n == 1) "part" else "parts"}" else "Still on this phone too"),
                listOf(Act("Done", Btn.SOLID) { vm.removeGroup(g.key, deleteFiles = false) })
            )
        }
        Stage.ERROR -> Head(
            "Something **went wrong**", listOf(s?.detail?.ifEmpty { null } ?: "Nothing was deleted from your phone"),
            listOf(Act("Try again", Btn.SOLID) { vm.retryNow(g.key) }, cancelAct)
        )
    }
}

@Composable
private fun TransfersTab(
    ui: TessuraUi, group: GroupUi?, now: Long, clipLink: String?, vm: TessuraViewModel,
    onAdd: (String) -> Unit, onDismissClip: () -> Unit, onSelect: (String) -> Unit, onCancel: (String) -> Unit,
    onPickPc: (String) -> Unit, onImpact: () -> Unit, onPair: () -> Unit, readClipboard: () -> String
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (group == null) {
            val pc = ui.pcs.firstOrNull { it.config.id == ui.defaultPcId }
            val anyOnline = ui.pcs.any { it.online }
            Scene(
                tiles = List(6) { TileUi("", 0f, TileKind.EMPTY) },
                pcName = if (pc?.online == true) pc.config.pcName else "No PC yet",
                pc = if (pc?.online == true) PcVis.OK else PcVis.NONE,
                beam = BeamVis.OFF, moving = false, launchAt = 0, onImpact = {}, modifier = Modifier.padding(top = 4.dp)
            )
            val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            Headline(if (hour < 12) "Good morning" else if (hour < 18) "Good afternoon" else "Good evening", "**Paste a link** to start")
            if (clipLink != null) ClipCard(clipLink, onAdd = { onAdd(clipLink) }, onDismiss = onDismissClip)
            Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("Paste links", if (clipLink == null) Btn.SOLID else Btn.OUTLINE) { onAdd("") }
                if (!anyOnline) PillButton("Pair a PC", Btn.OUTLINE, onClick = onPair)
            }
        } else {
            GroupView(ui, group, now, vm, onAdd, onSelect, onCancel, onPickPc, onImpact, readClipboard)
        }
    }
}

@Composable
private fun ColumnScope.GroupView(
    ui: TessuraUi, group: GroupUi, now: Long, vm: TessuraViewModel, onAdd: (String) -> Unit, onSelect: (String) -> Unit,
    onCancel: (String) -> Unit, onPickPc: (String) -> Unit, onImpact: () -> Unit, readClipboard: () -> String
) {
    run {
        val pcUi = ui.pcs.firstOrNull { it.config.id == group.pcId }
        val pcName = pcUi?.config?.pcName ?: "your PC"
        Scene(
            tiles = tilesOf(group),
            pcName = pcName,
            pc = when {
                group.stage == Stage.LOST -> PcVis.LOST
                pcUi?.online == true || group.stage == Stage.SENDING || group.stage == Stage.UNPACKING -> PcVis.OK
                else -> PcVis.NONE
            },
            beam = when (group.stage) {
                Stage.SENDING -> BeamVis.ON
                Stage.LOST -> BeamVis.BROKEN
                else -> BeamVis.OFF
            },
            moving = group.stage == Stage.SENDING,
            launchAt = group.send?.launchedAt ?: 0L,
            onImpact = onImpact,
            modifier = Modifier.padding(top = 4.dp)
        )
        val head = headFor(
            group, pcName, now, vm,
            pasteLink = {
                val url = LinkParser.extractUrls(readClipboard()).firstOrNull()
                if (url != null) vm.refreshLink(group.key, url) else onAdd("")
            },
            cancel = { onCancel(group.key) },
            pickPc = { onPickPc(group.key) }
        )
        Headline(group.name, head.title)
        if (head.stats.isNotEmpty()) {
            Text(
                head.stats.joinToString("   ·   "), color = TextSecondary, fontSize = 12.5.sp, textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 8.dp).padding(horizontal = 22.dp)
            )
        }
        if (head.password) PasswordRow(group.key) { vm.submitPassword(group.key, it) }
        if (head.acts.isNotEmpty()) {
            Row(Modifier.padding(top = 14.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                head.acts.forEach { PillButton(it.label, it.kind, onClick = it.run) }
            }
        }

        // Every game keeps its own row, tiles, password and PC; tap one to bring it up.
        val others = ui.groups.filter { it.key != group.key }
        if (others.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().padding(top = 22.dp).padding(horizontal = 18.dp)) {
                Text("Your other games", color = TextMuted, fontSize = 11.5.sp, modifier = Modifier.padding(bottom = 4.dp))
                others.forEach { g ->
                    HorizontalDivider(color = Line)
                    Row(
                        Modifier.fillMaxWidth().clickable { onSelect(g.key) }.padding(vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        MiniTiles(g)
                        Text(g.name, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text(stageLabel(g), color = TextSecondary, fontSize = 12.sp, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun Headline(small: String, title: String) {
    Column(Modifier.padding(top = 14.dp).padding(horizontal = 22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(small, color = TextSecondary, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(rich(title), color = TextSecondary, fontSize = 23.sp, lineHeight = 28.sp, textAlign = TextAlign.Center)
    }
}

@Composable
private fun ClipCard(link: String, onAdd: () -> Unit, onDismiss: () -> Unit) {
    Row(
        Modifier.padding(top = 16.dp).padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp))
            .background(Color(0xE610131A)).border(1.dp, LineStrong, RoundedCornerShape(14.dp)).padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text("Link in your clipboard", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(link.removePrefix("https://").removePrefix("http://"), color = TextSecondary, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        PillButton("Not this", Btn.GHOST, onClick = onDismiss)
        PillButton("Add", Btn.SOLID, onClick = onAdd)
    }
}

@Composable
private fun PasswordRow(key: String, onSubmit: (String) -> Unit) {
    var pw by remember(key) { mutableStateOf("") }
    Row(Modifier.padding(top = 14.dp).padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = pw, onValueChange = { pw = it }, singleLine = true, placeholder = { Text("Archive password") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onSubmit(pw) }),
            shape = RoundedCornerShape(22.dp), modifier = Modifier.weight(1f)
        )
        PillButton("Extract", Btn.SOLID, enabled = pw.isNotBlank()) { onSubmit(pw) }
    }
}

// ---------------------------------------------------------------------------
// Sheets
// ---------------------------------------------------------------------------

@Composable
private fun AddLinksSheet(ui: TessuraUi, initial: String, vm: TessuraViewModel, readClipboard: () -> String, onClose: () -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    val groups = remember(text) { LinkParser.group(LinkParser.extractUrls(text)) }
    val passwords = remember { mutableStateMapOf<String, String>() }
    val pcChoice = remember { mutableStateMapOf<String, String>() }
    var move by remember { mutableStateOf(ui.move) }
    var more by remember { mutableStateOf(false) }
    var limit by remember { mutableStateOf("") }
    var referer by remember { mutableStateOf("") }
    var cookie by remember { mutableStateOf("") }
    val total = groups.sumOf { it.urls.size }

    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 24.dp).navigationBarsPadding().imePadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column {
            Text("Add links", color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Text("Paste anything. Tessura pulls the links out and sorts them by game.", color = TextSecondary, fontSize = 13.sp)
        }
        OutlinedTextField(
            value = text, onValueChange = { text = it },
            placeholder = { Text("Paste links or a whole message here") },
            textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
            shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp, max = 150.dp)
        )
        PillButton("Paste from clipboard", Btn.OUTLINE) {
            val clip = readClipboard()
            if (clip.isNotBlank()) text = if (text.isBlank()) clip else text.trimEnd() + "\n" + clip
        }

        // One card per game: its parts, its own password, its own PC.
        groups.forEach { g ->
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).border(1.dp, Line, RoundedCornerShape(14.dp)).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(g.name, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text("${g.urls.size} ${if (g.urls.size == 1) "part" else "parts"}", color = TextSecondary, fontSize = 12.sp)
                }
                if (g.missing.isNotEmpty()) {
                    Text(
                        "Part ${g.missing.joinToString(", ") { partNo(it) }} isn't in what you pasted. Add it now or later.",
                        color = Warn, fontSize = 12.5.sp
                    )
                }
                OutlinedTextField(
                    value = passwords[g.key].orEmpty(), onValueChange = { passwords[g.key] = it }, singleLine = true,
                    placeholder = { Text("Password for ${g.name}, if it has one", fontSize = 13.sp) },
                    shape = RoundedCornerShape(22.dp), modifier = Modifier.fillMaxWidth()
                )
                if (ui.pcs.size > 1) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Send to", color = TextSecondary, fontSize = 12.5.sp)
                        val chosen = pcChoice[g.key] ?: ui.defaultPcId
                        ui.pcs.forEach { pc ->
                            PillButton(pc.config.pcName, if (pc.config.id == chosen) Btn.SOLID else Btn.OUTLINE) { pcChoice[g.key] = pc.config.id }
                        }
                    }
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("After the PC has it", color = TextPrimary, fontSize = 14.sp)
                Text(if (move) "Move frees the space on this phone" else "Copy keeps the files here too", color = TextSecondary, fontSize = 12.5.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PillButton("Move", if (move) Btn.SOLID else Btn.OUTLINE) { move = true }
                PillButton("Copy", if (!move) Btn.SOLID else Btn.OUTLINE) { move = false }
            }
        }
        PillButton(if (more) "Fewer options" else "More options", Btn.GHOST) { more = !more }
        if (more) {
            OutlinedTextField(
                value = limit, onValueChange = { limit = it.filter(Char::isDigit) }, singleLine = true, label = { Text("Speed limit in KB/s (empty = none)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(value = referer, onValueChange = { referer = it }, singleLine = true, label = { Text("Referer (some sites need it)") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = cookie, onValueChange = { cookie = it }, singleLine = true, label = { Text("Cookie") }, modifier = Modifier.fillMaxWidth())
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton("Cancel", Btn.OUTLINE, Modifier.weight(1f), onClick = onClose)
            PillButton(
                if (total == 0) "No links yet" else "Download $total ${if (total == 1) "part" else "parts"}",
                Btn.SOLID, Modifier.weight(1.4f), enabled = total > 0
            ) {
                vm.addLinks(
                    groups.map { AddGroup(it.key, it.urls, passwords[it.key].orEmpty(), pcChoice[it.key] ?: ui.defaultPcId) },
                    move, limit.toLongOrNull() ?: 0L, referer, cookie
                )
                onClose()
            }
        }
    }
}

@Composable
private fun CancelSheet(g: GroupUi, pc: String, vm: TessuraViewModel, onClose: () -> Unit) {
    val sending = g.send != null && g.stage != Stage.DONE
    val onPc = g.send?.verified?.size ?: 0
    Column(Modifier.padding(horizontal = 18.dp).padding(bottom = 28.dp).navigationBarsPadding(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (sending) "Stop sending ${g.name}?" else "Remove ${g.name}?", color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        Text(
            if (sending) "$onPc of ${g.parts.size} parts are already on $pc. Nothing has been deleted from this phone."
            else "${fmtBytes(g.downloadedBytes)} is downloaded so far.",
            color = TextSecondary, fontSize = 13.sp, modifier = Modifier.padding(bottom = 6.dp)
        )
        PillButton(if (sending) "Keep sending" else "Keep it", Btn.SOLID, Modifier.fillMaxWidth(), onClick = onClose)
        if (sending) {
            PillButton("Stop, keep the parts on the PC", Btn.OUTLINE, Modifier.fillMaxWidth()) { vm.cancelSend(g.key, removeFromPc = false); onClose() }
            PillButton("Stop and remove them from the PC", Btn.DANGER, Modifier.fillMaxWidth()) { vm.cancelSend(g.key, removeFromPc = true); onClose() }
        } else {
            PillButton("Remove, keep the files on this phone", Btn.OUTLINE, Modifier.fillMaxWidth()) { vm.removeGroup(g.key, deleteFiles = false); onClose() }
            PillButton("Remove and delete from this phone", Btn.DANGER, Modifier.fillMaxWidth()) { vm.removeGroup(g.key, deleteFiles = true); onClose() }
        }
    }
}

// ---------------------------------------------------------------------------
// PCs and Settings
// ---------------------------------------------------------------------------

@Composable
private fun PcCard(pc: PcUi, tag: String, tagSolid: Boolean, onClick: () -> Unit) {
    val usb = pc.config.transport == TransportMode.USB
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xD90E1117))
            .border(1.dp, if (tagSolid) Color.White.copy(alpha = 0.4f) else LineStrong, RoundedCornerShape(16.dp))
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(Modifier.size(width = 34.dp, height = 24.dp).border(1.4.dp, LineStrong, RoundedCornerShape(5.dp)))
        Column(Modifier.weight(1f)) {
            Text(pc.config.pcName, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Dot(if (pc.online) Ok else TextMuted)
                Text(
                    when {
                        pc.online && usb -> "Connected over USB"
                        pc.online -> "On this Wi-Fi"
                        usb -> "Plug in, then Check USB on the PC"
                        else -> "Not reachable right now"
                    },
                    color = TextSecondary, fontSize = 12.sp
                )
            }
        }
        Text(
            tag, color = if (tagSolid) Ink else TextSecondary, fontSize = 11.5.sp,
            modifier = Modifier.clip(CircleShape).background(if (tagSolid) Paper else Color.Transparent)
                .border(1.dp, if (tagSolid) Color.Transparent else LineStrong, CircleShape).padding(horizontal = 9.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun PcsTab(ui: TessuraUi, vm: TessuraViewModel, onPair: () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("Your PCs", color = TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 2.dp, top = 6.dp, bottom = 4.dp))
        ui.pcs.forEach { pc ->
            val isDefault = pc.config.id == ui.defaultPcId
            PcCard(pc, tag = if (isDefault) "Sending here" else "Use", tagSolid = isDefault) { vm.setDefaultPc(pc.config.id) }
            if (pc.config.transport == TransportMode.LAN && !isDefault) {
                Text(
                    "Forget ${pc.config.pcName}", color = TextMuted, fontSize = 12.sp,
                    modifier = Modifier.clickable { vm.forgetPc(pc.config.id) }.padding(horizontal = 4.dp, vertical = 6.dp)
                )
            }
        }
        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton("Pair another PC", Btn.SOLID, onClick = onPair)
            PillButton("Test speed", Btn.GHOST) { vm.testSpeed(ui.defaultPcId) }
        }
        if (ui.speedNote.isNotEmpty()) Text(ui.speedNote, color = TextSecondary, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 2.dp))
        Text(
            "Open Pair phone in Tessura on the PC and scan its code, once per PC. While a transfer is running Tessura stays connected in the background and finds the PC again by itself. Each game remembers which PC it is going to.",
            color = TextMuted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 2.dp, vertical = 8.dp)
        )
    }
}

@Composable
private fun SettingRow(title: String, hint: String, trailing: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, color = TextPrimary, fontSize = 14.sp)
            if (hint.isNotEmpty()) Text(hint, color = TextSecondary, fontSize = 12.5.sp)
        }
        trailing()
    }
}

@Composable
private fun SettingsTab(ui: TessuraUi, vm: TessuraViewModel) {
    var showKinds by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 16.dp)) {
        Text("Settings", color = TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp, bottom = 6.dp))
        SettingRow("After the PC has it", if (ui.move) "Move: frees the space on this phone" else "Copy: the files stay here too") {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PillButton("Move", if (ui.move) Btn.SOLID else Btn.OUTLINE) { vm.setMove(true) }
                PillButton("Copy", if (!ui.move) Btn.SOLID else Btn.OUTLINE) { vm.setMove(false) }
            }
        }
        HorizontalDivider(color = Line)
        SettingRow("Extract on the PC", "Unpacks the game as soon as every part arrives") {
            Switch(checked = ui.autoExtract, onCheckedChange = vm::setAutoExtract)
        }
        HorizontalDivider(color = Line)
        SettingRow("Connections per download", "More is faster on good links; 8 suits most") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                PillButton("−", Btn.OUTLINE, enabled = ui.connections > 1) { vm.setConnections(ui.connections - 1) }
                Text("${ui.connections}", color = TextPrimary, fontSize = 15.sp, textAlign = TextAlign.Center, modifier = Modifier.width(28.dp))
                PillButton("+", Btn.OUTLINE, enabled = ui.connections < 16) { vm.setConnections(ui.connections + 1) }
            }
        }
        HorizontalDivider(color = Line)
        SettingRow("Notifications", "Finished, failed, needs you, PC lost") {
            Switch(checked = ui.notifyOn, onCheckedChange = vm::setNotifyOn)
        }
        Text(
            if (showKinds) "Hide the list" else "Choose what to be told about", color = TextSecondary, fontSize = 12.5.sp,
            modifier = Modifier.clickable { showKinds = !showKinds }.padding(vertical = 8.dp)
        )
        if (showKinds) {
            NotifyKind.entries.forEach { kind ->
                HorizontalDivider(color = Line)
                SettingRow(kind.label, kind.hint) {
                    Switch(checked = ui.notifyKinds[kind] ?: kind.default, onCheckedChange = { vm.setNotifyKind(kind, it) }, enabled = ui.notifyOn)
                }
            }
        }
    }
}
