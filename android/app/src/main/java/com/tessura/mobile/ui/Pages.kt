package com.tessura.mobile.ui

import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tessura.mobile.core.AppState
import com.tessura.mobile.core.Stage
import com.tessura.mobile.core.TessuraCore
import com.tessura.mobile.core.fmtBytes
import com.tessura.mobile.core.fmtClock
import com.tessura.mobile.data.NotifyKind
import com.tessura.mobile.engine.QueueConfig
import com.tessura.mobile.engine.TransportMode
import com.tessura.mobile.ui.theme.Bad
import com.tessura.mobile.ui.theme.Line
import com.tessura.mobile.ui.theme.Paper
import com.tessura.mobile.ui.theme.TextMuted
import com.tessura.mobile.ui.theme.TextPrimary
import com.tessura.mobile.ui.theme.TextSecondary
import com.tessura.mobile.ui.theme.Type
import kotlinx.coroutines.delay

// ---------------------------------------------------------------------------
// PCs
// ---------------------------------------------------------------------------

@Composable
fun PcsPage(state: AppState, core: TessuraCore, onScan: () -> Unit) {
    val moving = state.items.filter { it.stage.sending || it.stage == Stage.SEND_PAUSED || it.stage == Stage.PART_FAILED || it.stage == Stage.NEEDS_PASSWORD }
    val chosen = state.pcs.firstOrNull { it.config.id == state.defaultPcId } ?: state.pcs.firstOrNull()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp)) {
        Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("PCs", style = Type.title, modifier = Modifier.weight(1f))
            GlassButton(onScan) {
                Icon(Icons.Outlined.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                Text("Add a PC")
            }
        }
        Wire(flowing = moving.any { it.stage == Stage.SENDING })
        if (moving.isEmpty()) {
            Text("Nothing is on its way right now. Finished downloads go from the Downloads list.", style = Type.meta, modifier = Modifier.padding(bottom = 6.dp))
        } else {
            moving.forEach { item ->
                ItemRow(item, picking = false, selected = false, onClick = {}, onPause = { core.pause(item.key) }, onResume = { core.resume(item.key) }, onSend = {})
            }
        }

        GroupTitle("Send to")
        state.pcs.forEachIndexed { i, pc ->
            val how = if (pc.config.transport == TransportMode.USB) "USB cable" else "Wi-Fi"
            val status = when {
                pc.online -> "$how · connected"
                pc.config.transport == TransportMode.USB -> "$how · plug it in and open Tessura on the PC"
                else -> "$how · not reachable right now"
            }
            SettingRow(pc.config.pcName, status, first = i == 0, onClick = { core.setDefaultPc(pc.config.id) }) {
                Radio(pc.config.id == chosen?.config?.id)
            }
        }
        if (chosen != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextBtn("Check its speed", { core.testSpeed(chosen.config.id) })
                TextBtn("Look again", { core.refreshPcs() })
                if (chosen.config.transport == TransportMode.LAN) TextBtn("Forget this PC", { core.forgetPc(chosen.config.id) }, color = Bad)
            }
        }
        if (state.speedNote.isNotEmpty()) Text(state.speedNote, style = Type.meta, modifier = Modifier.padding(horizontal = 8.dp))
        Spacer(Modifier.height(12.dp))
        Text(
            "To add a PC over Wi-Fi, open Tessura on it, go to Pair phone, and scan the code with Add a PC.",
            style = Type.meta, modifier = Modifier.padding(horizontal = 8.dp)
        )
    }
}

/** Phone, a line, PC. Short dashes travel along the line while something is being sent. */
@Composable
private fun Wire(flowing: Boolean) {
    val travel = if (flowing) {
        rememberInfiniteTransition(label = "wire").animateFloat(0f, 1f, infiniteRepeatable(tween(1500, easing = LinearEasing), RepeatMode.Restart), label = "dash")
    } else {
        null
    }
    Row(Modifier.fillMaxWidth().height(88.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.Smartphone, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(36.dp))
        Canvas(Modifier.weight(1f).height(8.dp).padding(horizontal = 14.dp)) {
            val y = size.height / 2
            drawLine(Line, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
            if (travel != null) {
                val dash = 22.dp.toPx()
                for (n in 0 until 3) {
                    val t = (travel.value + n / 3f) % 1f
                    val x = (size.width - dash) * t
                    val fade = if (t < 0.12f) t / 0.12f else if (t > 0.88f) (1f - t) / 0.12f else 1f
                    drawRoundRect(Paper.copy(alpha = fade), Offset(x, y - 1.5.dp.toPx()), Size(dash, 3.dp.toPx()), CornerRadius(3.dp.toPx()))
                }
            }
        }
        Icon(Icons.Outlined.Computer, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(36.dp))
    }
}

@Composable
fun Radio(selected: Boolean) {
    Canvas(Modifier.padding(horizontal = 9.dp).size(22.dp)) {
        if (selected) {
            drawCircle(Paper, radius = size.minDimension / 2 - 3.25.dp.toPx(), style = Stroke(6.5.dp.toPx()))
        } else {
            drawCircle(TextMuted, radius = size.minDimension / 2 - 0.75.dp.toPx(), style = Stroke(1.5.dp.toPx()))
        }
    }
}

// ---------------------------------------------------------------------------
// Settings
// ---------------------------------------------------------------------------

private val speedSteps = listOf(0, 1, 2, 5, 10, 20)

@Composable
fun SettingsPage(state: AppState, core: TessuraCore) {
    val s = state.settings
    val context = LocalContext.current
    val main = state.queues.firstOrNull { it.config.id == QueueConfig.MAIN_ID }?.config ?: QueueConfig.Main
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 32.dp)) {
        Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Settings", style = Type.title)
        }
        Text("Downloading", style = Type.group, modifier = Modifier.padding(top = 4.dp, bottom = 2.dp))
        SettingRow("Connections per file", first = true) {
            Stepper(s.connections, 1..16, { core.setConnections(it) }, "connections per file")
        }
        SettingRow("Downloads at once") {
            Stepper(main.maxAtOnce, 1..8, { core.saveQueue(main.copy(maxAtOnce = it)) }, "downloads at once")
        }
        SettingRow(
            "Speed limit", "For downloads added from now on. Tap to change.",
            onClick = { core.setSpeedLimitMb(speedSteps[(speedSteps.indexOf(s.speedLimitMb).coerceAtLeast(0) + 1) % speedSteps.size]) }
        ) {
            Text(if (s.speedLimitMb == 0) "None" else "${s.speedLimitMb} MB/s", style = Type.label.copy(color = TextSecondary))
        }
        SettingRow("Wait for Wi-Fi", "Nothing downloads on mobile data") {
            Toggle(s.wifiOnly, { core.setWifiOnly(it) }, "Wait for Wi-Fi")
        }
        SettingRow("Saved in", "${s.saveTo} · ${fmtBytes(s.freeBytes)} free")

        GroupTitle("Sending to a PC")
        SettingRow("Once it is on the PC", first = true) {
            Segmented(listOf("Delete here", "Keep"), if (s.move) 0 else 1, { core.setMove(it == 0) })
        }
        SettingRow("Unpack archives on the PC") {
            Toggle(s.autoExtract, { core.setAutoExtract(it) }, "Unpack archives on the PC")
        }

        GroupTitle("Tell me when")
        NotifyKind.entries.forEachIndexed { i, kind ->
            SettingRow(kind.label, kind.hint, first = i == 0) {
                Toggle(s.notify[kind] != false, { core.setNotify(kind, it) }, kind.label)
            }
        }
        SettingRow("Play sounds", "A soft glass tap when a file lands on the PC or fails") {
            Toggle(s.sounds, { core.setSounds(it) }, "Play sounds")
        }

        GroupTitle("Tessura")
        val update = state.update
        if (update != null) {
            SettingRow("Tessura ${update.version} is out", "You have ${s.version}", first = true) {
                GlassButton({ openLink(context, update.url) }, primary = true) { Text("Get it") }
            }
        }
        SettingRow(
            "Look for updates",
            if (s.updateCheck) "Checks GitHub when the app starts and tells you. Nothing installs by itself." else "Off: no checking, and no update notice",
            first = update == null
        ) {
            Toggle(s.updateCheck, { core.setUpdateCheck(it) }, "Look for updates")
        }
        SettingRow("Check now", state.updateNote, onClick = { core.checkForUpdate() })
        SettingRow("Version", s.version)
        SettingRow("Made by", TessuraCore.MADE_BY)
        SettingRow("Project page", TessuraCore.REPO_URL.removePrefix("https://"), onClick = { openLink(context, TessuraCore.REPO_URL) })
    }
}

/** Open a web page in the phone's browser. */
private fun openLink(context: Context, url: String) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

// ---------------------------------------------------------------------------
// One queue
// ---------------------------------------------------------------------------

private val dayLetters = listOf("M", "T", "W", "T", "F", "S", "S")
private val dayNames = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")

@Composable
fun QueuePage(state: AppState, core: TessuraCore, id: String, onBack: () -> Unit) {
    val queue = state.queues.firstOrNull { it.config.id == id }
    if (queue == null) {
        // A queue made a moment ago arrives a beat later; only leave if it really is gone.
        LaunchedEffect(id) {
            delay(800)
            onBack()
        }
        return
    }
    val cfg = queue.config
    val context = LocalContext.current
    val isMain = id == QueueConfig.MAIN_ID
    var name by remember(id) { mutableStateOf(cfg.name) }
    val inside = state.items.filter { it.queueId == id && it.stage != Stage.ON_PC && it.stage != Stage.ON_PHONE && !it.stage.sending }

    fun pickTime(current: Int, save: (Int) -> Unit) {
        TimePickerDialog(context, { _, hour, minute -> save(hour * 60 + minute) }, current / 60, current % 60, true).show()
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 32.dp)) {
        Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
            IconBtn(Icons.AutoMirrored.Outlined.ArrowBack, "Back", onBack, Modifier.padding(end = 4.dp))
            Text(if (isMain) "Main queue" else cfg.name.ifBlank { "Queue" }, style = Type.title, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(queue.note, style = Type.label)
                Text(if (queue.waiting == 1) "1 download in it" else "${queue.waiting} downloads in it", style = Type.meta)
            }
            if (queue.open) GlassButton({ core.forceQueue(id, false) }) { Text("Stop") }
            else GlassButton({ core.forceQueue(id, true) }, primary = true) { Text("Start now") }
        }
        if (!isMain) {
            Field(name, { name = it; core.saveQueue(cfg.copy(name = it.take(24))) }, "Queue name", Modifier.padding(bottom = 4.dp))
        }
        SettingRow("Downloads at once", first = true) {
            Stepper(cfg.maxAtOnce, 1..8, { core.saveQueue(cfg.copy(maxAtOnce = it)) }, "downloads at once")
        }
        SettingRow("When one finishes") {
            Segmented(listOf("Keep here", "Send to PC"), if (cfg.sendWhenDone) 1 else 0, { core.saveQueue(cfg.copy(sendWhenDone = it == 1)) })
        }
        SettingRow("Run on a schedule", if (cfg.scheduled) "" else "It runs whenever something is in it") {
            Toggle(cfg.scheduled, { core.saveQueue(cfg.copy(scheduled = it)) }, "Run on a schedule")
        }
        if (cfg.scheduled) {
            Row(Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 14.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                dayLetters.forEachIndexed { i, letter ->
                    val day = i + 1
                    val on = day in cfg.days
                    Box(
                        Modifier.weight(1f).height(40.dp).clip(RoundedCornerShape(10.dp))
                            .background(if (on) Color(0x1FFFFFFF) else Color.Transparent)
                            .border(1.dp, if (on) Color.Transparent else Line, RoundedCornerShape(10.dp))
                            .clickable(role = Role.Checkbox, onClickLabel = dayNames[i]) {
                                core.saveQueue(cfg.copy(days = if (on) cfg.days - day else cfg.days + day))
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(letter, style = Type.button.copy(color = if (on) TextPrimary else TextMuted))
                    }
                }
            }
            SettingRow("Start at", first = true, onClick = { pickTime(cfg.startMin) { core.saveQueue(cfg.copy(startMin = it)) } }) {
                Text(fmtClock(cfg.startMin), style = Type.label.copy(color = TextSecondary, fontFeatureSettings = "tnum"))
            }
            SettingRow("Stop at", onClick = { pickTime(cfg.stopMin) { core.saveQueue(cfg.copy(stopMin = it)) } }) {
                Text(fmtClock(cfg.stopMin), style = Type.label.copy(color = TextSecondary, fontFeatureSettings = "tnum"))
            }
        }
        SettingRow("Wait for Wi-Fi") {
            Toggle(cfg.wifiOnly, { core.saveQueue(cfg.copy(wifiOnly = it)) }, "Wait for Wi-Fi")
        }
        SettingRow("Wait until charging") {
            Toggle(cfg.chargingOnly, { core.saveQueue(cfg.copy(chargingOnly = it)) }, "Wait until charging")
        }

        GroupTitle("In this queue")
        if (inside.isEmpty()) {
            Text("Nothing yet. Pick this queue when you add links, or move a download here.", style = Type.meta, modifier = Modifier.padding(top = 6.dp))
        }
        inside.forEach { item ->
            ItemRow(item, picking = false, selected = false, onClick = {}, onPause = { core.pause(item.key) }, onResume = { core.resume(item.key) }, onSend = {})
        }
        if (!isMain) {
            Spacer(Modifier.height(16.dp))
            TextBtn("Delete this queue", { core.deleteQueue(id); onBack() }, color = Bad)
            Text("Its downloads move to the main queue.", style = Type.meta, modifier = Modifier.padding(horizontal = 8.dp))
        }
    }
}
