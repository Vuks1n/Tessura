package com.tessura.mobile.ui

import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.tessura.mobile.core.AddItem
import com.tessura.mobile.core.AppState
import com.tessura.mobile.core.ItemUi
import com.tessura.mobile.core.Stage
import com.tessura.mobile.core.TessuraCore
import com.tessura.mobile.core.fmtBytes
import com.tessura.mobile.engine.ArchivePartDetector
import com.tessura.mobile.engine.DownloadStatus
import com.tessura.mobile.engine.FileKind
import com.tessura.mobile.engine.LinkParser
import com.tessura.mobile.engine.QueueConfig
import com.tessura.mobile.ui.theme.Bad
import com.tessura.mobile.ui.theme.TextSecondary
import com.tessura.mobile.ui.theme.Type
import com.tessura.mobile.ui.theme.Warn
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

// ---------------------------------------------------------------------------
// Add links
// ---------------------------------------------------------------------------

/** One thing the pasted text will download: a file, or an archive with all its parts. */
private data class Found(
    val key: String,
    val name: String,
    val ext: String,
    val urls: List<String>,
    val isArchive: Boolean,
    val missing: List<Int>
)

/** Sort pasted links into downloads. Links already on the list, and second copies of a file, are left out. */
private fun sortLinks(urls: List<String>, known: (String) -> Boolean): Pair<List<Found>, Int> {
    val seen = HashSet<String>()
    val fresh = urls.filter { url -> !known(url) && seen.add(LinkParser.fileNameOf(url).lowercase()) }
    val found = LinkParser.group(fresh).map { g ->
        val first = LinkParser.fileNameOf(g.urls.first())
        val part = ArchivePartDetector.parse(first)
        val ext = part?.format?.let { if (it == "split") "PART" else it.uppercase() }
            ?: first.substringAfterLast('.', "").let { if (it.isEmpty() || it.length > 4) "FILE" else it.uppercase() }
        Found(g.key, g.name, ext, g.urls, part != null, g.missing)
    }
    return found to (urls.size - fresh.size)
}

@Composable
fun AddSheet(state: AppState, core: TessuraCore, initialText: String, onDone: () -> Unit) {
    var text by remember(initialText) { mutableStateOf(initialText) }
    val clipboard = LocalClipboardManager.current
    val urls = remember(text) { LinkParser.extractUrls(text) }
    val sorted = remember(urls) { sortLinks(urls) { core.knowsUrl(it) } }
    val found = sorted.first
    val skipped = sorted.second
    val sizes = remember { mutableStateMapOf<String, Long>() }
    val passwords = remember { mutableStateMapOf<String, String>() }
    var queueId by remember { mutableStateOf(QueueConfig.MAIN_ID) }
    val queues = state.queues.map { it.config }
    val queue = queues.firstOrNull { it.id == queueId } ?: QueueConfig.Main
    var sendWhenDone by remember(queueId) { mutableStateOf(queue.sendWhenDone) }

    // Ask each link how big it is, a moment after the text stops changing.
    LaunchedEffect(urls) {
        delay(500)
        for (item in found) {
            for (url in item.urls) {
                if (url !in sizes) launch { sizes[url] = core.sizeOf(url) }
            }
        }
    }

    val count = found.sumOf { it.urls.size }
    val known = found.flatMap { it.urls }.mapNotNull { sizes[it] }.filter { it > 0 }
    val total = known.sum()
    val fits = total <= state.settings.freeBytes || state.settings.freeBytes <= 0

    Text("Add links", style = Type.sheetTitle)
    Spacer(Modifier.height(12.dp))
    Field(text, { text = it }, "Paste one link or a whole list. Any file works.", singleLine = false, minHeight = 96.dp, style = Type.meta.copy(color = TextSecondary))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            when {
                urls.isEmpty() -> "No links yet"
                skipped == 0 -> if (urls.size == 1) "1 link" else "${urls.size} links"
                else -> "${urls.size} links, $skipped left out (already here, or a second copy)"
            },
            style = Type.meta, modifier = Modifier.weight(1f)
        )
        TextBtn("Paste", {
            val pasted = clipboard.getText()?.text.orEmpty()
            if (pasted.isNotBlank()) text = if (text.isBlank()) pasted else text.trimEnd() + "\n" + pasted
        })
    }

    found.forEach { item ->
        val got = item.urls.mapNotNull { sizes[it] }
        val size = when {
            got.size < item.urls.size -> "Checking the size…"
            got.any { it <= 0 } -> "Size unknown"
            else -> fmtBytes(got.sum())
        }
        Row(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 10.dp)) {
            Text(item.ext, style = Type.tag, modifier = Modifier.width(46.dp).padding(top = 3.dp))
            Column(Modifier.weight(1f)) {
                Text(item.name, style = Type.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (item.urls.size > 1) "${item.urls.size} parts · $size" else size, style = Type.meta)
                if (item.missing.isNotEmpty()) {
                    Text("Part ${item.missing.joinToString(", ")} is not in the list", style = Type.meta.copy(color = Warn))
                }
            }
        }
        if (item.isArchive) {
            Field(passwords[item.key].orEmpty(), { passwords[item.key] = it }, "Archive password, if it has one", Modifier.padding(start = 46.dp, bottom = 6.dp), password = true)
        }
    }

    Spacer(Modifier.height(8.dp))
    SettingRow("Start") {
        val index = queues.indexOfFirst { it.id == queueId }.coerceAtLeast(0)
        Segmented(queues.map { if (it.id == QueueConfig.MAIN_ID) "Now" else it.name }.take(3), index.coerceAtMost(2), { queueId = queues[it].id })
    }
    SettingRow("Send to the PC when done", state.pcs.firstOrNull { it.config.id == state.defaultPcId }?.config?.pcName.orEmpty()) {
        Toggle(sendWhenDone, { sendWhenDone = it }, "Send to the PC when done")
    }
    Spacer(Modifier.height(8.dp))
    GlassButton(
        onClick = {
            core.addLinks(found.map { AddItem(it.urls, passwords[it.key].orEmpty()) }, queueId, sendWhenDone)
            onDone()
        },
        modifier = Modifier.fillMaxWidth(), primary = true, enabled = count > 0 && fits, height = 52.dp
    ) {
        Icon(Icons.Outlined.FileDownload, contentDescription = null, modifier = Modifier.size(18.dp))
        Text(if (count == 1) "Download 1 file" else "Download $count files")
    }
    Text(
        when {
            !fits -> "Not enough room: these need ${fmtBytes(total)}, this phone has ${fmtBytes(state.settings.freeBytes)} free."
            total > 0 -> "${fmtBytes(total)}. This phone has ${fmtBytes(state.settings.freeBytes)} free."
            else -> "This phone has ${fmtBytes(state.settings.freeBytes)} free."
        },
        style = Type.meta.copy(color = if (fits) TextSecondary else Bad),
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
    )
}

// ---------------------------------------------------------------------------
// Folders and queues
// ---------------------------------------------------------------------------

@Composable
fun FoldersSheet(state: AppState, kind: FileKind?, onKind: (FileKind?) -> Unit, onQueue: (String) -> Unit, onNew: () -> Unit) {
    Text("Folders", style = Type.sheetTitle)
    Spacer(Modifier.height(6.dp))
    SettingRow("Everything", first = true, onClick = { onKind(null) }) {
        Text(state.items.size.toString(), style = Type.label.copy(color = TextSecondary))
        Radio(kind == null)
    }
    FileKind.entries.forEach { k ->
        SettingRow(k.label, onClick = { onKind(k) }) {
            Text(state.items.count { it.kind == k }.toString(), style = Type.label.copy(color = TextSecondary))
            Radio(kind == k)
        }
    }
    GroupTitle("Queues")
    state.queues.forEachIndexed { i, q ->
        val atOnce = "${q.config.maxAtOnce} at once"
        SettingRow(if (q.config.id == QueueConfig.MAIN_ID) "Main" else q.config.name, "$atOnce · ${q.note.replaceFirstChar { it.lowercase() }}", first = i == 0, onClick = { onQueue(q.config.id) }) {
            TextBtn("Edit", { onQueue(q.config.id) })
        }
    }
    Spacer(Modifier.height(12.dp))
    GlassButton(onNew, Modifier.fillMaxWidth(), height = 48.dp) {
        Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
        Text("New queue")
    }
}

@Composable
fun MoveSheet(state: AppState, onPick: (String) -> Unit) {
    Text("Move to a queue", style = Type.sheetTitle)
    Spacer(Modifier.height(6.dp))
    state.queues.forEachIndexed { i, q ->
        SettingRow(if (q.config.id == QueueConfig.MAIN_ID) "Main" else q.config.name, q.note, first = i == 0, onClick = { onPick(q.config.id) })
    }
}

// ---------------------------------------------------------------------------
// One download, up close
// ---------------------------------------------------------------------------

/** Hand a finished file to whichever app opens that kind of file. */
private fun openFile(context: Context, path: String): Boolean = runCatching {
    val file = File(path)
    val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
    context.startActivity(
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    )
}.isSuccess

@Composable
fun DetailSheet(item: ItemUi, state: AppState, core: TessuraCore, onMove: () -> Unit, onDelete: () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    var link by remember(item.key) { mutableStateOf("") }
    var password by remember(item.key) { mutableStateOf("") }
    var note by remember(item.key) { mutableStateOf("") }
    val stage = item.stage

    Text(item.name, style = Type.sheetTitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
    Text(metaOf(item), style = Type.meta, modifier = Modifier.padding(top = 2.dp))
    if (item.isSet) Tiles(tilesOf(item), Modifier.padding(top = 10.dp))
    if (note.isNotEmpty()) Text(note, style = Type.meta.copy(color = Warn), modifier = Modifier.padding(top = 8.dp))

    Row(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            stage.downloading -> GlassButton({ core.pause(item.key) }) { Text("Pause") }
            stage == Stage.PAUSED -> GlassButton({ core.resume(item.key) }, primary = true) { Text("Continue") }
            stage == Stage.DOWNLOAD_FAILED -> GlassButton({ core.resume(item.key) }, primary = true) { Text("Try again") }
            stage == Stage.ON_PHONE -> {
                GlassButton({ core.send(item.key); onClose() }, primary = true) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text("Send to ${item.pcName}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (!item.isSet) GlassButton({ if (!openFile(context, item.path)) note = "No app on this phone opens this kind of file." }) { Text("Open") }
            }
            stage == Stage.SENDING || stage == Stage.SEND_QUEUED || stage == Stage.PC_LOST -> {
                GlassButton({ core.pause(item.key) }) { Text("Pause") }
                GlassButton({ core.cancelSend(item.key, removeFromPc = true); onClose() }) { Text("Stop and remove from the PC") }
            }
            stage == Stage.SEND_PAUSED || stage == Stage.PART_FAILED || stage == Stage.ERROR ->
                GlassButton({ core.resume(item.key) }, primary = true) { Text("Send again") }
            stage == Stage.ON_PC -> GlassButton({ core.send(item.key); onClose() }) { Text("Send again") }
            else -> Unit
        }
    }

    if (stage == Stage.LINK_EXPIRED || stage == Stage.DOWNLOAD_FAILED) {
        Text("A fresh link for the same file continues where this one stopped.", style = Type.meta, modifier = Modifier.padding(top = 8.dp, bottom = 6.dp))
        Field(link, { link = it }, "Paste the new link")
        Spacer(Modifier.height(8.dp))
        GlassButton({ core.refreshLink(item.key, link); onClose() }, primary = true, enabled = link.isNotBlank()) { Text("Use this link") }
    }

    if (item.isArchive && stage != Stage.ON_PC) {
        Spacer(Modifier.height(8.dp))
        Field(password, { password = it }, if (item.hasPassword) "A password is saved. Type a new one to change it." else "Archive password, if it has one", password = true)
        Spacer(Modifier.height(8.dp))
        if (stage == Stage.NEEDS_PASSWORD) {
            GlassButton({ core.submitPassword(item.key, password); onClose() }, primary = true, enabled = password.isNotBlank()) { Text("Unpack with this password") }
        } else {
            GlassButton({ core.setPassword(item.key, password); note = "Password saved."; password = "" }, enabled = password.isNotBlank()) { Text("Save password") }
        }
    }

    if (item.isSet) {
        GroupTitle("Parts")
        item.parts.forEachIndexed { i, part ->
            val how = when {
                item.send?.verified?.contains(part.name) == true || stage == Stage.ON_PC -> "On the PC"
                part.status == DownloadStatus.COMPLETED -> "On this phone"
                part.status == DownloadStatus.DOWNLOADING -> "${(part.downloaded * 100 / part.total.coerceAtLeast(1)).toInt()}%"
                part.status == DownloadStatus.FAILED -> "Stopped"
                part.status == DownloadStatus.LINK_EXPIRED -> "Link expired"
                part.status == DownloadStatus.PAUSED -> "Paused"
                else -> "Waiting"
            }
            SettingRow(part.name, "${fmtBytes(part.total)} · $how", first = i == 0)
        }
    }

    if (state.pcs.size > 1 && stage != Stage.ON_PC) {
        GroupTitle("Send to")
        state.pcs.forEachIndexed { i, pc ->
            SettingRow(pc.config.pcName, if (pc.online) "Connected" else "Not reachable right now", first = i == 0, onClick = { core.setPcFor(item.key, pc.config.id) }) {
                Radio(pc.config.id == item.pcId)
            }
        }
    }

    if (stage.downloading || stage == Stage.PAUSED) {
        GroupTitle("While it downloads")
        SettingRow("Send to the PC when done", first = true) {
            Toggle(item.sendWhenDone, { core.setSendWhenDone(item.key, it) }, "Send to the PC when done")
        }
        SettingRow("Queue", item.queueName, onClick = onMove) {
            TextBtn("Move", onMove)
        }
    }

    Spacer(Modifier.height(12.dp))
    TextBtn("Delete", onDelete, color = Bad)
}
