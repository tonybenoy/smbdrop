package com.tonybenoy.smbdrop.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tonybenoy.smbdrop.data.Destination
import com.tonybenoy.smbdrop.smb.Duplicates
import com.tonybenoy.smbdrop.smb.RemoteEntry
import com.tonybenoy.smbdrop.smb.SmbConn
import com.tonybenoy.smbdrop.smb.Deleted
import com.tonybenoy.smbdrop.smb.Trash
import com.tonybenoy.smbdrop.smb.trashStore
import com.tonybenoy.smbdrop.smb.toSmbError
import kotlinx.coroutines.*

private const val MAX_FILES = 20_000

private class Scan(val groups: List<List<RemoteEntry>>, val scanned: Int, val skippedFolders: Int, val truncated: Boolean)

/** Identical files under [root], with a choice of which copies to remove. One copy of each always stays. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DuplicatesScreen(vm: AppVm, d: Destination, root: String, startInGrid: Boolean, onClose: () -> Unit) {
    var grid by remember { mutableStateOf(startInGrid) }
    val scope = rememberCoroutineScope()
    var scan by remember { mutableStateOf<Scan?>(null) }
    var status by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var remove by remember { mutableStateOf(setOf<String>()) }
    var confirm by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var round by remember { mutableIntStateOf(0) }
    val snack = remember { SnackbarHostState() }
    BackHandler { if (!working) onClose() }

    LaunchedEffect(round) {
        scan = null; error = null; remove = emptySet(); status = tr("Listing files…")
        try {
            scan = withContext(Dispatchers.IO) {
                SmbConn(d).use { c ->
                    val files = ArrayList<RemoteEntry>()
                    val folders = ArrayDeque(listOf(root))
                    var skipped = 0
                    while (folders.isNotEmpty() && files.size < MAX_FILES) {
                        ensureActive()
                        val p = folders.removeFirst()
                        val list = try { c.list(p) } catch (e: Exception) { if (p == root) throw e; skipped++; continue }
                        for (e in list) {
                            if (e.name.startsWith(".") || e.name == "@eaDir" || e.name == "#recycle" || e.name.endsWith(".smbdrop-part")) continue
                            if (e.isDir) folders.add(e.path) else files += e
                        }
                        status = trf("%1\$d files found…", files.size)
                    }
                    val job = coroutineContext
                    val groups = Duplicates.find(files, c::reader, { c.fileId(it.path) }, { job.ensureActive() }) { done, total ->
                        status = trf("Comparing %1\$s of %2\$s…", fmtBytes(done), fmtBytes(total))
                    }
                    Scan(groups, files.size, skipped, folders.isNotEmpty())
                }
            }
            // Suggest removing every copy but the first (least nested, then oldest).
            remove = scan!!.groups.flatMap { g -> g.drop(1).map { it.path } }.toSet()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = tr(e.toSmbError().userMessage) }
    }

    fun removeSelected() {
        val groups = scan?.groups ?: return
        val selected = remove
        working = true
        job = scope.launch {
            var moved = emptyList<Deleted>()
            var failed = 0
            var differing = 0
            try {
                withContext(Dispatchers.IO) {
                    vm.app.pool.use(d) { c ->
                        val running = coroutineContext
                        // First read everything in full. Nothing is touched until that is done, so cancelling is safe.
                        val work = groups.mapNotNull { g ->
                            val out = g.filter { it.path in selected }
                            val keep = g.firstOrNull { it.path !in selected }
                            if (out.isEmpty() || keep == null) null else keep to out
                        }
                        val total = work.sumOf { (keep, out) -> keep.size * (out.size + 1) }
                        var done = 0L
                        val verified = work.flatMap { (keep, out) ->
                            val same = Duplicates.confirm(keep, out, c::reader, { running.ensureActive() }) {
                                done += it; status = trf("Checking %1\$s of %2\$s…", fmtBytes(done), fmtBytes(total))
                            }
                            differing += out.size - same.size
                            same.map { keep to it }
                        }
                        running.ensureActive()
                        if (verified.isEmpty()) return@use
                        // Last look before moving: both the copy and the one being kept must be unchanged.
                        val ready = verified.filter { (keep, e) ->
                            (try { c.size(keep.path) == keep.size && c.size(e.path) == e.size } catch (ex: Exception) { false })
                                .also { if (!it) failed++ }
                        }.map { it.second }.distinctBy { it.path }
                        val result = Trash.move(vm.app.pool.trashStore(d), ready)
                        moved = result.items; failed += result.failed
                    }
                }
            } catch (ex: CancellationException) { throw ex }
            catch (ex: Exception) { error = tr(ex.toSmbError().userMessage) }
            finally { working = false }
            val gone = moved.map { it.original }.toSet()
            scan = scan?.let { s -> Scan(s.groups.map { g -> g.filter { it.path !in gone } }.filter { it.size > 1 }, s.scanned - gone.size, s.skippedFolders, s.truncated) }
            remove = remove - gone
            var undone = false
            try {
                if (differing > 0) snack.showSnackbar(trf("%1\$d file(s) weren't identical or couldn't be read, so they were kept", differing))
                if (failed > 0) snack.showSnackbar(trf("%1\$d file(s) couldn't be removed", failed))
                if (moved.isNotEmpty()) {
                    val r = withTimeoutOrNull(8000) { snack.showSnackbar(trf("Removed %1\$d duplicate(s)", moved.size), tr("Undo"), duration = SnackbarDuration.Indefinite) }
                    if (r == SnackbarResult.ActionPerformed) {
                        undone = true
                        val lost = withContext(Dispatchers.IO) { val s = vm.app.pool.trashStore(d); moved.count { runCatching { Trash.restore(s, it) }.isFailure } }
                        if (lost > 0) snack.showSnackbar(trf("%1\$d item(s) couldn't be restored. Look in Recently deleted.", lost))
                        round++
                    }
                }
            } finally {
                // Also runs if the screen is left while Undo is showing.
                if (!undone && !d.keepDeleted) vm.app.removeForGood(d, moved)
            }
        }
    }

    val groups = scan?.groups ?: emptyList()
    val picked = groups.flatten().filter { it.path in remove }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.statusBarsPadding().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ if (!working) onClose() }) { Icon(Icons.Filled.ArrowBack, tr("Back")) }
                Column(Modifier.weight(1f)) {
                    Text(tr("Duplicates"), style = MaterialTheme.typography.headlineMedium)
                    Text("${d.nickname} › ${root.ifEmpty { "/" }}", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                TextButton({ grid = !grid }) { Text(if (grid) tr("List") else tr("Grid")) }
            }
            val s = scan
            if (error != null) Box(Modifier.padding(16.dp)) { StatusCard(tr("Couldn't open folder"), error!!, danger(), tr("Retry")) { round++ } }
            else if (s == null) Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text(status) }
            else {
                Column(Modifier.padding(horizontal = 20.dp)) {
                    Text(trf("%1\$d files checked", s.scanned), style = MaterialTheme.typography.bodySmall)
                    if (groups.isNotEmpty()) Text(tr("Likely duplicates from a quick comparison. Files are compared in full before anything is removed."), style = MaterialTheme.typography.bodySmall)
                    if (s.truncated) Text(trf("Only the first %1\$d files were checked. Run it in a subfolder for the rest.", MAX_FILES), color = warning(), style = MaterialTheme.typography.bodySmall)
                    if (s.skippedFolders > 0) Text(trf("%1\$d folder(s) couldn't be read", s.skippedFolders), color = warning(), style = MaterialTheme.typography.bodySmall)
                }
                if (groups.isEmpty()) EmptyState("📂", tr("No duplicates found"))
                LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(20.dp, 8.dp, 20.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(groups, key = { it[0].path }) { g ->
                        Card28 {
                            Text(trf("%1\$d copies · %2\$s each", g.size, fmtBytes(g[0].size)), style = MaterialTheme.typography.titleSmall)
                            @Composable
                            fun copy(e: RemoteEntry) {
                                val on = e.path in remove
                                // The last copy that would stay can't be ticked.
                                val allowed = (on || g.count { it.path !in remove } > 1) && !working
                                val toggle = Modifier.clickable(enabled = allowed) { remove = if (on) remove - e.path else remove + e.path }
                                val verdict = @Composable { Text(if (on) tr("Remove") else tr("Keep"), style = MaterialTheme.typography.labelMedium, color = if (on) danger() else success()) }
                                if (grid) Column(toggle.width(104.dp).padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Box(Modifier.size(96.dp), contentAlignment = Alignment.Center) {
                                        FileThumb(vm, d, e, 96)
                                        Checkbox(on, null, Modifier.align(Alignment.TopEnd), enabled = allowed)
                                    }
                                    Text(e.path.removePrefix(if (root.isEmpty()) "" else "$root/"), style = MaterialTheme.typography.labelSmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                    verdict()
                                } else Row(toggle.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Checkbox(on, null, enabled = allowed)
                                    Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) { FileThumb(vm, d, e, 44) }
                                    Column(Modifier.weight(1f)) {
                                        Text(e.path, style = MaterialTheme.typography.bodyMedium)
                                        Text(java.text.DateFormat.getDateInstance().format(java.util.Date(e.modified)), style = MaterialTheme.typography.bodySmall)
                                        verdict()
                                    }
                                }
                            }
                            if (grid) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { g.forEach { copy(it) } }
                            else g.forEach { copy(it) }
                        }
                    }
                }
                if (working) Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(status, Modifier.weight(1f))
                        TextButton({ job?.cancel() }) { Text(tr("Cancel")) }
                    }
                }
                else if (picked.isNotEmpty()) Button({ confirm = true }, Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), enabled = !working, shape = Pill) {
                    Text(trf("Remove %1\$d · %2\$s", picked.size, fmtBytes(picked.sumOf { it.size })))
                }
            }
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).padding(bottom = 72.dp))
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text(trf("Delete %1\$d item(s)?", picked.size)) },
        text = { Text(if (d.keepDeleted) trf("They move to Recently deleted and can be restored for %1\$d days. Space is freed when they are removed from there.", Trash.KEEP_DAYS) else tr("They are removed from the server. You can undo for a few seconds.")) },
        confirmButton = { TextButton({ confirm = false; removeSelected() }) { Text(tr("Remove"), color = danger()) } },
        dismissButton = { TextButton({ confirm = false }) { Text(tr("Cancel")) } })
}

private fun SmbConn.reader(e: RemoteEntry): Duplicates.Reader {
    val f = openRead(e.path)
    return object : Duplicates.Reader {
        override fun read(at: Long, buf: ByteArray, off: Int, len: Int) = f.read(buf, at, off, len)
        override fun close() = f.close()
    }
}
