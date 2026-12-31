package com.tonybenoy.smbdrop.ui

import android.content.Intent
import android.graphics.BitmapFactory
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tonybenoy.smbdrop.data.BadFile
import com.tonybenoy.smbdrop.data.BadPassword
import com.tonybenoy.smbdrop.data.Crypto
import com.tonybenoy.smbdrop.data.Destination
import com.tonybenoy.smbdrop.data.Lock
import com.tonybenoy.smbdrop.transfer.Locking
import com.tonybenoy.smbdrop.provider.Thumbs
import com.tonybenoy.smbdrop.routing.Names
import com.tonybenoy.smbdrop.smb.RemoteEntry
import com.tonybenoy.smbdrop.smb.SortBy
import com.tonybenoy.smbdrop.smb.Sorting
import com.tonybenoy.smbdrop.smb.Trash
import com.tonybenoy.smbdrop.smb.trashStore
import com.tonybenoy.smbdrop.discovery.WakeOnLan
import com.tonybenoy.smbdrop.smb.toSmbError
import com.tonybenoy.smbdrop.transfer.Enqueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val imageExt = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic")

@Composable
fun BrowseScreen(vm: AppVm, openQueue: () -> Unit, openSettings: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val dests by vm.destinations.collectAsState(); val favs by vm.favourites.collectAsState(); val online by vm.online.collectAsState()
    var dest by object {
        operator fun getValue(t: Any?, p: kotlin.reflect.KProperty<*>): Destination? = dests.firstOrNull { it.id == vm.browseDestId }
        operator fun setValue(t: Any?, p: kotlin.reflect.KProperty<*>, v: Destination?) { vm.browseDestId = v?.id }
    }
    var path by object {
        operator fun getValue(t: Any?, p: kotlin.reflect.KProperty<*>): String = vm.browsePath
        operator fun setValue(t: Any?, p: kotlin.reflect.KProperty<*>, v: String) { vm.browsePath = v }
    }
    var entries by remember { mutableStateOf<List<RemoteEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var grid by remember { mutableStateOf(false) }
    val sortPrefs = remember { ctx.getSharedPreferences("browse", android.content.Context.MODE_PRIVATE) }
    var sort by remember { mutableStateOf(SortBy.entries.firstOrNull { it.name == sortPrefs.getString("sort", null) } ?: SortBy.NAME) }
    var descending by remember { mutableStateOf(sortPrefs.getBoolean("descending", sort.startsDescending)) }
    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var globalQuery by remember { mutableStateOf("") }
    var typeFilter by remember { mutableStateOf("all") }
    var menu by remember { mutableStateOf(false) }
    var moreMenu by remember { mutableStateOf(false) }
    var movePick by remember { mutableStateOf(false) }
    val recentPrefs = remember { ctx.getSharedPreferences("search", android.content.Context.MODE_PRIVATE) }
    var recents by remember { mutableStateOf(recentPrefs.getString("recent", "")!!.split('\n').filter { it.isNotBlank() }) }
    fun saveRecent(q: String) {
        val n = (listOf(q.trim()) + recents.filter { !it.equals(q.trim(), true) }).take(5)
        recents = n; recentPrefs.edit().putString("recent", n.joinToString("\n")).apply()
    }
    val openCount = vm.open.collectAsState().value.count { it.destinationId == vm.browseDestId }
    var lastOpen by remember { mutableIntStateOf(0) }
    val hits by vm.searchHits.collectAsState(); val busy by vm.searchBusy.collectAsState(); val failed by vm.searchFailed.collectAsState()
    LaunchedEffect(globalQuery) { vm.searchAll(globalQuery) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    LaunchedEffect(vm.browseDestId, vm.browsePath) { selected = emptySet() }   // a selection belongs to the folder it was made in
    var dialog by remember { mutableStateOf<String?>(null) }   // mkdir | rename | delete | move
    var text by remember { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(openCount) { if (openCount < lastOpen) reload++; lastOpen = openCount }   // a transfer finished: show the new file
    var offlineOpen by remember { mutableStateOf(false) }
    var duplicates by remember { mutableStateOf(false) }
    var deletedOpen by remember { mutableStateOf(false) }
    var waking by remember { mutableStateOf(false) }
    val offlineItems by vm.app.db.offline().all().collectAsState(emptyList())
    var copyStep by remember { mutableStateOf<String?>(null) }   // null | "dest" | "folder"
    var copyDest by remember { mutableStateOf<Destination?>(null) }
    val snack = remember { SnackbarHostState() }
    val unlocker = rememberUnlocker()
    var pickLock by remember { mutableStateOf<Locking?>(null) }     // chosen with "Upload with password"

    /** The start of a file on the server, enough to recognise its encryption and test a password. */
    suspend fun headOf(x: Destination, p: String): ByteArray = withContext(Dispatchers.IO) {
        vm.app.pool.use(x) { c -> c.openRead(p).use { f ->
            val b = ByteArray(Lock.HEADER_MAX); var got = 0
            while (got < b.size) { val n = f.read(b, got.toLong(), got, b.size - got); if (n <= 0) break; got += n }
            b.copyOf(got)
        } }
    }

    fun uploadWithPassword() {
        val x = dest ?: return
        scope.launch {
            val secret = unlocker.newPassword() ?: return@launch
            pickLock = Locking(x.encFormat.ifEmpty { Lock.ZIP }, secret)
        }
    }

    LaunchedEffect(dest?.id, path, reload) {
        val d = dest ?: return@LaunchedEffect
        loading = true; error = null
        withContext(Dispatchers.IO) {
            try { entries = vm.app.pool.use(d) { it.list(path) } } catch (e: Exception) { error = tr(e.toSmbError().userMessage); entries = emptyList() }
        }
        loading = false
    }
    LaunchedEffect(dest?.id) {
        val d = dest ?: return@LaunchedEffect
        withContext(Dispatchers.IO) {
            runCatching { Trash.purgeExpired(vm.app.pool.trashStore(d)) }
        }
    }
    BackHandler(dest != null) {
        if (selected.isNotEmpty()) selected = emptySet()
        else if (path.isNotEmpty()) path = path.substringBeforeLast('/', "") else dest = null
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        val d = dest ?: return@rememberLauncherForActivityResult
        val locking = pickLock; pickLock = null
        if (uris.isNotEmpty()) scope.launch {
            // An encrypted server without a saved password: ask now rather than queue files that can't be sent.
            val use = locking ?: if (d.encFormat.isNotEmpty() && d.encSecret.isEmpty()) Locking(d.encFormat, unlocker.newPassword() ?: return@launch) else null
            Enqueue.upload(ctx, uris.map { Enqueue.describe(ctx, it) }, d.id, path, trf("Upload to %1\$s", d.nickname), "browse", locking = use)
        }
    }

    fun docUri(d: Destination, p: String) = DocumentsContract.buildDocumentUri("com.tonybenoy.smbdrop.documents", "${d.id}:$p")

    if (offlineOpen) { OfflineScreen(vm) { offlineOpen = false }; return }
    if (dest == null) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item { ScreenTitle(tr("Browse")) }
            if (dests.isNotEmpty()) item { Box(Modifier.padding(horizontal = 20.dp)) {
                OutlinedTextField(globalQuery, { globalQuery = it }, singleLine = true, modifier = Modifier.fillMaxWidth(), placeholder = { Text(tr("Search all servers")) },
                    leadingIcon = { Icon(Icons.Filled.Search, null) },
                    trailingIcon = { if (globalQuery.isNotEmpty()) IconButton({ globalQuery = "" }) { Icon(Icons.Filled.Close, tr("Clear")) } })
            } }
            if (globalQuery.trim().length < 2 && recents.isNotEmpty() && dests.isNotEmpty()) {
                item { Box(Modifier.padding(horizontal = 20.dp)) { SectionLabel(tr("Recent searches")) } }
                items(recents, key = { "r$it" }) { r -> Text("   $r", Modifier.fillMaxWidth().clickable { globalQuery = r }.padding(horizontal = 20.dp, vertical = 12.dp)) }
            }
            if (globalQuery.trim().length >= 2) {
                item { Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("all" to "All", "folders" to "Folders", "images" to "Images", "videos" to "Videos", "docs" to "Documents").forEach { (k, l) -> FilterChip(typeFilter == k, { typeFilter = k }, { Text(tr(l)) }) }
                } }
                if (busy) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) }
                if (failed > 0) item { Text(trf("%1\$d server(s) couldn't be searched", failed), Modifier.padding(horizontal = 20.dp), color = danger(), style = MaterialTheme.typography.bodySmall) }
                val docExt = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "odt", "ods", "csv", "md", "rtf")
                val filtered = hits.filter { h -> when (typeFilter) {
                    "folders" -> h.entry.isDir
                    "images" -> !h.entry.isDir && Thumbs.kind(h.entry.name) == "image"
                    "videos" -> !h.entry.isDir && Thumbs.kind(h.entry.name) == "video"
                    "docs" -> !h.entry.isDir && Names.ext(h.entry.name) in docExt
                    else -> true } }
                if (!busy && filtered.isEmpty()) item { EmptyState("🔎", tr("No matches"), hint = tr("Nothing here matches your search")) }
                else if (filtered.isNotEmpty()) item { Text(trf("%1\$d results", filtered.size), Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                items(filtered, key = { "s${it.dest.id}:${it.entry.path}" }) { h ->
                    Row(Modifier.fillMaxWidth().clickable {
                        saveRecent(globalQuery); dest = h.dest; path = if (h.entry.isDir) h.entry.path else h.entry.path.substringBeforeLast('/', ""); globalQuery = ""
                    }.padding(horizontal = 20.dp, vertical = 8.dp).heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(if (h.entry.isDir) Icons.Filled.Folder else Icons.Filled.InsertDriveFile, null, tint = if (h.entry.isDir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        Column(Modifier.weight(1f)) {
                            Text(h.entry.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${h.dest.nickname} › ${h.entry.path.substringBeforeLast('/', "").ifEmpty { "/" }}" + if (h.entry.isDir) "" else " · ${fmtBytes(h.entry.size)}",
                                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            } else {
            if (offlineItems.isNotEmpty()) item { Box(Modifier.padding(horizontal = 20.dp)) { Card28(onClick = { offlineOpen = true }) {
                Text("📥 " + tr("Available offline"), style = MaterialTheme.typography.titleSmall)
                Text(if (offlineItems.size == 1) tr("1 item saved on this phone") else trf("%1\$d items saved on this phone", offlineItems.size), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) } } }
            if (dests.isEmpty()) item { EmptyState("🔎", tr("Let's find your NAS or PC"), tr("Add a server")) { openSettings() } }
            items(dests, key = { "d${it.id}" }) { d ->
                Box(Modifier.padding(horizontal = 20.dp)) {
                    Card28(onClick = { dest = d; path = "" }) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            DestChip(d)
                            Column(Modifier.weight(1f)) { Text("${d.host}/${d.share}", style = MaterialTheme.typography.bodyMedium) }
                            StatusDot(online[d.id])
                            Text(when (online[d.id]) { true -> tr("Online"); false -> tr("Offline"); else -> "…" }, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
            if (favs.isNotEmpty()) {
                item { Box(Modifier.padding(horizontal = 20.dp)) { SectionLabel(tr("Favourites")) } }
                items(favs, key = { "f${it.id}" }) { f ->
                    val d = dests.firstOrNull { it.id == f.destinationId } ?: return@items
                    Text("★ ${d.nickname} › ${f.path.ifEmpty { "/" }}", Modifier.fillMaxWidth().clickable { dest = d; path = f.path }.padding(horizontal = 20.dp, vertical = 12.dp))
                }
            }
            }
        }
        return
    }
    val d = dest!!
    if (duplicates) { DuplicatesScreen(vm, d, path, grid) { duplicates = false; reload++ }; return }
    if (deletedOpen) { RecentlyDeletedScreen(vm, d) { deletedOpen = false; reload++ }; return }
    val shown = Sorting.sort(entries.filter { query.isBlank() || it.name.contains(query, true) }, sort, descending)
    val isFav = favs.any { it.destinationId == d.id && it.path == path }

    suspend fun offerUndo(msg: String, moved: List<Triple<String, String, Boolean>>) {
        val r = withTimeoutOrNull(6000) { snack.showSnackbar(msg, tr("Undo"), duration = SnackbarDuration.Indefinite) }
        if (r == SnackbarResult.ActionPerformed) {
            withContext(Dispatchers.IO) { runCatching { vm.app.pool.use(d) { c -> moved.reversed().forEach { (from, to, dir) -> c.rename(to, from, dir) } } } }
            reload++
        }
    }
    /** Offers Undo. If this server doesn't keep deleted files, they are removed once that offer ends. */
    suspend fun offerRestore(r: Trash.Moved) {
        var undone = false
        try {
            if (r.failed > 0) snack.showSnackbar(trf("%1\$d file(s) couldn't be removed", r.failed))
            if (r.items.isEmpty()) return
            val msg = if (r.items.size == 1) trf("Deleted %1\$s", r.items[0].name) else trf("Deleted %1\$d items", r.items.size)
            undone = withTimeoutOrNull(6000) { snack.showSnackbar(msg, tr("Undo"), duration = SnackbarDuration.Indefinite) } == SnackbarResult.ActionPerformed
            if (!undone) return
            val lost = withContext(Dispatchers.IO) { val s = vm.app.pool.trashStore(d); r.items.count { runCatching { Trash.restore(s, it) }.isFailure } }
            reload++
            if (lost > 0) snack.showSnackbar(trf("%1\$d item(s) couldn't be restored. Look in Recently deleted.", lost))
        } finally {
            // Also runs if the screen is left while Undo is showing.
            if (!undone && !d.keepDeleted) vm.app.removeForGood(d, r.items)
        }
    }
    fun startDownload() {
        val picked = selected.mapNotNull { p -> entries.firstOrNull { it.path == p } }; selected = emptySet()
        scope.launch {
            val files = withContext(Dispatchers.IO) {
                val out = mutableListOf<Pair<String, RemoteEntry>>()
                runCatching { vm.app.pool.use(d) { c ->
                    for (top in picked) {
                        if (!top.isDir) { out += top.name to top; continue }
                        val q = ArrayDeque(listOf(top.path))
                        while (q.isNotEmpty() && out.size < 2000) c.list(q.removeFirst()).forEach { if (it.isDir) q.add(it.path) else out += "${top.name} - ${it.name}" to it }
                    }
                } }
                out
            }
            var queued = 0
            for ((label, e) in files) {
                var name = label; var locking = Locking.NONE
                if (Lock.formatOfName(e.name) != null) {
                    val head = runCatching { headOf(d, e.path) }.getOrNull()
                    val format = head?.let { Lock.detect(it) }
                    if (head != null && format != null) {
                        val secret = unlocker.passwordFor(format, head) ?: break     // cancelled
                        name = Lock.plainName(label); locking = Locking(format, secret)
                    }
                }
                Enqueue.download(ctx, d.id, e.path, name, e.size, locking); queued++
            }
            snack.showSnackbar(if (queued == 0) tr("Nothing to download") else trf("Downloading %1\$d file(s)", queued))
        }
    }
    fun doMove(folder: String) {
        val picked = selected.mapNotNull { p -> entries.firstOrNull { it.path == p } }; selected = emptySet()
        val target = Names.sanitizePath(folder)
        val bad = picked.filter { it.isDir && (target == it.path || target.startsWith(it.path + "/")) }
        val movable = picked - bad.toSet()
        scope.launch {
            val moved = withContext(Dispatchers.IO) {
                try { vm.app.pool.use(d) { c ->
                    if (target.isNotEmpty()) c.mkdirs(target)
                    movable.mapNotNull { e -> val to = listOf(target, e.name).filter { it.isNotEmpty() }.joinToString("/"); if (to == e.path) null else { c.rename(e.path, to, e.isDir); Triple(e.path, to, e.isDir) } }
                } } catch (ex: Exception) { error = tr(ex.toSmbError().userMessage); emptyList() }
            }
            reload++
            if (bad.isNotEmpty()) snack.showSnackbar(tr("Can't move a folder into itself"))
            if (moved.isNotEmpty()) offerUndo(trf("Moved %1\$d item(s)", moved.size), moved)
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            // glass top bar with breadcrumb
            Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).statusBarsPadding().padding(horizontal = 8.dp, vertical = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ if (path.isNotEmpty()) path = path.substringBeforeLast('/', "") else dest = null }) { Icon(Icons.Filled.ArrowBack, tr("Back")) }
                    Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                        Text(d.nickname, Modifier.clickable { path = "" }.padding(4.dp), fontWeight = FontWeight.SemiBold)
                        var acc = ""
                        path.split('/').filter { it.isNotEmpty() }.forEach { seg ->
                            acc = if (acc.isEmpty()) seg else "$acc/$seg"; val target = acc
                            Text(" › "); Text(seg, Modifier.clickable { path = target }.padding(4.dp))
                        }
                    }
                    IconButton({ searching = !searching; if (!searching) query = "" }) { Icon(Icons.Filled.Search, tr("Search")) }
                    IconButton({ vm.toggleFav(d.id, path) }) { Icon(Icons.Filled.Star, tr("Favourite"), tint = if (isFav) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline) }
                    Box {
                        IconButton({ menu = true }) { Icon(Icons.Filled.MoreVert, tr("More")) }
                        DropdownMenu(menu, { menu = false }) {
                            // Tapping the current order again reverses it.
                            SortBy.entries.forEach { k -> DropdownMenuItem({ Text((if (sort != k) "     " else if (descending) "↓  " else "↑  ") + tr(k.label)) }, {
                                descending = if (sort == k) !descending else k.startsDescending; sort = k; menu = false
                                sortPrefs.edit().putString("sort", k.name).putBoolean("descending", descending).apply()
                            }) }
                            HorizontalDivider()
                            DropdownMenuItem({ Text(if (grid) tr("List") else tr("Grid")) }, { grid = !grid; menu = false })
                            DropdownMenuItem({ Text(tr("New folder")) }, { text = ""; dialog = "mkdir"; menu = false })
                            DropdownMenuItem({ Text(tr("Upload with password…")) }, { menu = false; uploadWithPassword() })
                            DropdownMenuItem({ Text(tr("Find duplicates")) }, { menu = false; duplicates = true })
                            DropdownMenuItem({ Text(tr("Recently deleted")) }, { menu = false; deletedOpen = true })
                        }
                    }
                }
                if (searching) OutlinedTextField(query, { query = it }, singleLine = true, placeholder = { Text(tr("Search this folder")) }, modifier = Modifier.fillMaxWidth())
                if (selected.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ selected = emptySet() }) { Icon(Icons.Filled.Close, tr("Clear")) }
                    Text(trf("%1\$d selected", selected.size), fontWeight = FontWeight.Medium)
                }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (openCount > 0) Text(trf("%1\$d transferring · View queue", openCount), Modifier.fillMaxWidth().clickable { openQueue() }.padding(horizontal = 20.dp, vertical = 10.dp),
                color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
            error?.let { Box(Modifier.padding(16.dp)) { StatusCard(tr("Couldn't open folder"), it, danger(), tr("Retry")) { reload++ } } }
            if (error != null && d.mac.isNotEmpty()) OutlinedButton({
                waking = true
                scope.launch {
                    if (withContext(Dispatchers.IO) { WakeOnLan.send(d.mac) }) { delay(20_000); reload++ }
                    else snack.showSnackbar(tr("Couldn't send the wake signal"))
                    waking = false
                }
            }, Modifier.padding(horizontal = 16.dp), enabled = !waking) { Text(if (waking) tr("Waking the server…") else tr("Wake server")) }
            if (!loading && error == null && shown.isEmpty()) {
                if (query.isNotBlank() && entries.isNotEmpty()) EmptyState("🔎", tr("No matches"), hint = tr("Nothing here matches your search"))
                else EmptyState("📂", tr("This folder is empty"), tr("Upload here")) { picker.launch("*/*") }
            }

            fun click(e: RemoteEntry) {
                if (selected.isNotEmpty()) { selected = if (e.path in selected) selected - e.path else selected + e.path; return }
                if (e.isDir) { path = e.path; query = ""; searching = false } else {
                    scope.launch {
                        val head = if (Lock.formatOfName(e.name) != null) runCatching { headOf(d, e.path) }.getOrNull() else null
                        val format = head?.let { Lock.detect(it) }
                        val shownName = if (format != null) Lock.plainName(e.name) else e.name
                        val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(Names.ext(shownName)) ?: "*/*"
                        // Many viewers (e.g. gallery apps) can't open a document-provider URI and silently show their home screen.
                        // Small files are cached and shared through a plain FileProvider URI; big ones stream through the provider.
                        val uri = try {
                            if (format != null) {
                            if (e.size > 100L shl 20) { snack.showSnackbar(tr("Too large to open here. Download it instead.")); return@launch }
                            // Ask every time, also for a cached copy: the plain file must not open without the password.
                            val secret = unlocker.passwordFor(format, head!!) ?: return@launch
                            withContext(Dispatchers.IO) {
                                val dir = java.io.File(ctx.cacheDir, "open/${d.id}/decrypted").apply { deleteRecursively(); mkdirs() }   // one plain copy at a time
                                val f = java.io.File(dir, shownName)
                                vm.app.pool.use(d) { c -> c.openRead(e.path).use { r -> Lock.decrypting(format, r.inputStream, Crypto.decrypt(secret)).use { i -> f.outputStream().use { o -> i.copyTo(o) } } } }
                                androidx.core.content.FileProvider.getUriForFile(ctx, "com.tonybenoy.smbdrop.files", f)
                            }
                        } else if (e.size in 0..(100L shl 20)) withContext(Dispatchers.IO) {
                                val f = java.io.File(ctx.cacheDir, "open/${d.id}/${e.name}").also { it.parentFile?.mkdirs() }
                                if (!f.exists() || f.length() != e.size) vm.app.pool.use(d) { c -> c.openRead(e.path).use { r -> f.outputStream().use { o -> val buf = ByteArray(1 shl 20); var pos = 0L; while (pos < e.size) { val n = r.read(buf, pos, 0, minOf(buf.size.toLong(), e.size - pos).toInt()); if (n <= 0) break; o.write(buf, 0, n); pos += n } } } }
                                androidx.core.content.FileProvider.getUriForFile(ctx, "com.tonybenoy.smbdrop.files", f)
                            } else docUri(d, e.path)
                        } catch (ex: Exception) {
                        if (format != null) java.io.File(ctx.cacheDir, "open/${d.id}/decrypted").deleteRecursively()
                        snack.showSnackbar(tr(if (ex is BadPassword || ex is BadFile) ex.message!! else ex.toSmbError().userMessage)); return@launch
                    }
                        // Plain VIEW: the user's default app wins; Android shows its own picker only when none is set.
                        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        view.clipData = android.content.ClipData.newRawUri("", uri)
                        try { ctx.startActivity(view) } catch (ex: Exception) { snack.showSnackbar(tr("No app can open this file")) }
                    }
                }
            }
            if (grid) LazyVerticalGrid(GridCells.Adaptive(110.dp), contentPadding = PaddingValues(12.dp, 8.dp, 12.dp, 96.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                gridItems(shown, key = { it.path }) { e ->
                    val sel = e.path in selected
                    Column(Modifier.clip(Shapes28).background(if (sel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer)
                        .combinedClickable(onClick = { click(e) }, onLongClick = { selected = selected + e.path }).padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.size(90.dp).clip(RoundedCornerShapeSmall), contentAlignment = Alignment.Center) { FileThumb(vm, d, e, 90) }
                        Text(e.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
                    }
                }
            } else LazyColumn(contentPadding = PaddingValues(bottom = 96.dp)) {
                items(shown, key = { it.path }) { e ->
                    val sel = e.path in selected
                    Row(Modifier.animateItem().fillMaxWidth().background(if (sel) MaterialTheme.colorScheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent)
                        .combinedClickable(onClick = { click(e) }, onLongClick = { selected = selected + e.path }).padding(horizontal = 16.dp, vertical = 8.dp).heightIn(min = 56.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(Modifier.size(44.dp).clip(RoundedCornerShapeSmall), contentAlignment = Alignment.Center) { FileThumb(vm, d, e, 44) }
                        Column(Modifier.weight(1f)) {
                            Text(e.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(if (e.isDir) tr("Folder") else "${fmtBytes(e.size)} · ${java.text.DateFormat.getDateInstance().format(java.util.Date(e.modified))}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).padding(bottom = 84.dp))
        if (selected.isEmpty()) Box(Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 16.dp)) {
            var uploadMenu by remember { mutableStateOf(false) }
            ExtendedFloatingActionButton({ uploadMenu = true }) { Icon(Icons.Filled.Add, null); Spacer(Modifier.width(6.dp)); Text(tr("Upload")) }
            DropdownMenu(uploadMenu, { uploadMenu = false }) {
                DropdownMenuItem({ Text(if (d.encFormat.isEmpty()) tr("Upload files") else tr("Upload files (encrypted)")) }, { uploadMenu = false; picker.launch("*/*") })
                DropdownMenuItem({ Text(tr("Upload with password…")) }, { uploadMenu = false; uploadWithPassword() })
            }
        } else Surface(Modifier.align(Alignment.BottomCenter).padding(horizontal = 12.dp).padding(bottom = 12.dp).fillMaxWidth(), shape = Shapes28, color = MaterialTheme.colorScheme.surfaceContainerHigh, tonalElevation = 6.dp, shadowElevation = 6.dp) {
            Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                TextButton({ startDownload() }) { Text(tr("Download")) }
                IconButton({
                    val uris = selected.mapNotNull { p -> entries.firstOrNull { it.path == p && !it.isDir }?.let { docUri(d, it.path) } }
                    if (uris.isNotEmpty()) ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
                        .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
                }) { Icon(Icons.Filled.Share, tr("Share")) }
                IconButton({ dialog = "delete" }) { Icon(Icons.Filled.Delete, tr("Delete"), tint = danger()) }
                Box {
                    IconButton({ moreMenu = true }) { Icon(Icons.Filled.MoreVert, tr("More")) }
                    DropdownMenu(moreMenu, { moreMenu = false }) {
                        if (selected.size == 1) DropdownMenuItem({ Text(tr("Rename")) }, { moreMenu = false; text = entries.first { it.path == selected.first() }.name; dialog = "rename" })
                        DropdownMenuItem({ Text(tr("Move")) }, { moreMenu = false; movePick = true })
                        DropdownMenuItem({ Text(tr("Copy to…")) }, { moreMenu = false; copyStep = "dest" })
                        DropdownMenuItem({ Text(tr("Keep offline")) }, { moreMenu = false
                            val picked = selected.mapNotNull { p -> entries.firstOrNull { it.path == p } }
                            selected = emptySet()
                            scope.launch {
                                picked.forEach { e -> if (vm.app.db.offline().find(d.id, e.path) == null) vm.app.db.offline().insert(com.tonybenoy.smbdrop.data.OfflineItem(destinationId = d.id, path = e.path, isDir = e.isDir, name = e.name)) }
                                com.tonybenoy.smbdrop.transfer.OfflineWorker.syncNow(ctx)
                                snack.showSnackbar(trf("Keeping %1\$d item(s) offline", picked.size))
                            }
                        })
                    }
                }
            }
        }
    }

    unlocker.Dialog()
    // Open the file picker once the password dialog is done.
    LaunchedEffect(pickLock) { if (pickLock != null) picker.launch("*/*") }

    if (movePick) FolderPickerSheet(d, path, { folder -> movePick = false; doMove(folder) }, { movePick = false })
    if (copyStep == "dest") GlassSheet({ copyStep = null }) {
        Text(tr("Copy to which server?"), style = MaterialTheme.typography.titleLarge)
        dests.forEach { x -> DestChip(x, Modifier.fillMaxWidth().padding(vertical = 4.dp)) { copyDest = x; copyStep = "folder" } }
    }
    if (copyStep == "folder") copyDest?.let { target ->
        FolderPickerSheet(target, "", { folder ->
            val picked = selected.mapNotNull { p -> entries.firstOrNull { it.path == p } }
            copyStep = null; selected = emptySet()
            scope.launch { Enqueue.copy(ctx, d, picked, target.id, folder, trf("Copy to %1\$s", target.nickname)) }
        }, { copyStep = null })
    }
    dialog?.let { which ->
        AlertDialog(onDismissRequest = { dialog = null },
            title = { Text(when (which) { "mkdir" -> tr("New folder"); "rename" -> tr("Rename"); else -> trf("Delete %1\$d item(s)?", selected.size) }) },
            text = { if (which == "delete") Text(if (d.keepDeleted) trf("They move to Recently deleted and can be restored for %1\$d days.", Trash.KEEP_DAYS) else tr("They are removed from the server. You can undo for a few seconds.")) else OutlinedTextField(text, { text = it }, singleLine = true, label = { Text(tr("Name")) }) },
            confirmButton = {
                TextButton(enabled = which == "delete" || text.isNotBlank(), onClick = {
                    val what = which; dialog = null
                    scope.launch(Dispatchers.IO) {
                        var renamed: Triple<String, String, Boolean>? = null
                        var deleted: Trash.Moved? = null
                        try {
                            if (what == "delete") deleted = Trash.move(vm.app.pool.trashStore(d), selected.mapNotNull { p -> entries.firstOrNull { it.path == p } })
                            else vm.app.pool.use(d) { c ->
                                when (what) {
                                    "mkdir" -> c.mkdirs(listOf(path, Names.sanitize(text)).filter { it.isNotEmpty() }.joinToString("/"))
                                    "rename" -> entries.firstOrNull { it.path == selected.first() }?.let { e -> val np = listOf(path, Names.sanitize(text)).filter { it.isNotEmpty() }.joinToString("/"); c.rename(e.path, np, e.isDir); renamed = Triple(e.path, np, e.isDir) }
                                }
                            }
                        } catch (e: Exception) { error = tr(e.toSmbError().userMessage) }
                        selected = emptySet(); reload++
                        renamed?.let { r -> launch { offerUndo(tr("Renamed"), listOf(r)) } }
                        deleted?.let { r -> scope.launch { offerRestore(r) } }
                    }
                }) { Text(if (which == "delete") tr("Delete") else tr("OK"), color = if (which == "delete") danger() else MaterialTheme.colorScheme.primary) }
            },
            dismissButton = { TextButton({ dialog = null }) { Text(tr("Cancel")) } })
    }
}

private val RoundedCornerShapeSmall = androidx.compose.foundation.shape.RoundedCornerShape(12.dp)

private val thumbMem = object : android.util.LruCache<String, androidx.compose.ui.graphics.ImageBitmap>(80) {}

@Composable
internal fun FileThumb(vm: AppVm, d: Destination, e: RemoteEntry, px: Int) {
    val ctx = LocalContext.current
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    if (e.isDir) { Icon(Icons.Filled.Folder, null, Modifier.size((px * 0.7f).dp), tint = MaterialTheme.colorScheme.primary); return }
    val kind = Thumbs.kind(e.name)
    if (kind == null) { Icon(Icons.Filled.InsertDriveFile, null, Modifier.size((px * 0.6f).dp), tint = tint); return }
    var bmp by remember(e.path) { mutableStateOf(thumbMem.get(e.path)) }
    LaunchedEffect(e.path) {
        if (bmp != null) return@LaunchedEffect
        // Permit is taken inside the coroutine, so rows scrolled past before their turn are cancelled without ever loading.
        bmp = Thumbs.gate.withPermit {
            withContext(Dispatchers.IO) {
                try {
                    Thumbs.get(ctx, vm.app, d, e.path, 256)?.let { f ->
                        val o = BitmapFactory.Options().apply { inPreferredConfig = android.graphics.Bitmap.Config.RGB_565 }
                        BitmapFactory.decodeFile(f.path, o)?.asImageBitmap()
                    }
                } catch (t: OutOfMemoryError) { thumbMem.evictAll(); null }
            }
        }?.also { thumbMem.put(e.path, it) }
    }
    val b = bmp
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (b != null) Image(b, e.name, Modifier.fillMaxSize(), contentScale = if (kind == "pdf") ContentScale.Fit else ContentScale.Crop)
        else Icon(when (kind) { "video" -> Icons.Filled.Videocam; "pdf" -> Icons.Filled.PictureAsPdf; else -> Icons.Filled.Image }, null, Modifier.size((px * 0.6f).dp), tint = tint)
        if (kind == "video") Text("▶", Modifier.align(Alignment.BottomStart).padding(3.dp).background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.55f), androidx.compose.foundation.shape.RoundedCornerShape(6.dp)).padding(horizontal = 4.dp),
            color = androidx.compose.ui.graphics.Color.White, fontSize = (px / 5).coerceAtLeast(9).sp)
    }
}
