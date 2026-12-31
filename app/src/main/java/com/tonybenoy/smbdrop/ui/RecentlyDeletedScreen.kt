package com.tonybenoy.smbdrop.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tonybenoy.smbdrop.data.Destination
import com.tonybenoy.smbdrop.smb.Deleted
import com.tonybenoy.smbdrop.smb.Trash
import com.tonybenoy.smbdrop.smb.toSmbError
import com.tonybenoy.smbdrop.smb.trashStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Restore or permanently remove what was deleted from one server in the last [Trash.KEEP_DAYS] days. */
@Composable
fun RecentlyDeletedScreen(vm: AppVm, d: Destination, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val store = remember(d) { vm.app.pool.trashStore(d) }
    var items by remember { mutableStateOf<List<Deleted>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var round by remember { mutableIntStateOf(0) }
    var doomed by remember { mutableStateOf<List<Deleted>?>(null) }     // awaiting "delete forever" confirmation
    val snack = remember { SnackbarHostState() }
    BackHandler { if (!busy) onClose() }

    val restored by vm.app.deletions.restored.collectAsState()
    LaunchedEffect(round, restored) {
        error = null
        try { items = withContext(Dispatchers.IO) { Trash.purgeExpired(store); Trash.list(store) } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = tr(e.toSmbError().userMessage) }
    }

    /** Apply [action] to each item, carrying on past failures. */
    fun act(targets: List<Deleted>, done: String, action: (Deleted) -> Unit) {
        busy = true
        scope.launch {
            val failed = withContext(Dispatchers.IO) { targets.count { runCatching { action(it) }.isFailure } }
            busy = false; round++
            snack.showSnackbar(if (failed == 0) trf(done, targets.size) else trf("%1\$d item(s) failed", failed))
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.statusBarsPadding().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ if (!busy) onClose() }) { Icon(Icons.Filled.ArrowBack, tr("Back")) }
                Column(Modifier.weight(1f)) {
                    Text(tr("Recently deleted"), style = MaterialTheme.typography.headlineMedium)
                    Text(d.nickname, style = MaterialTheme.typography.bodySmall)
                }
            }
            val list = items
            if (error != null) Box(Modifier.padding(16.dp)) { StatusCard(tr("Couldn't open folder"), error!!, danger(), tr("Retry")) { round++ } }
            else if (list == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else {
                Text(if (d.keepDeleted) trf("Items are removed for good after %1\$d days.", Trash.KEEP_DAYS) else tr("Keep deleted files is off for this server, so new deletes are permanent."), Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (list.isEmpty()) EmptyState("📂", tr("Nothing here"))
                else Row(Modifier.padding(horizontal = 12.dp)) {
                    TextButton({ act(list, "Restored %1\$d item(s)") { Trash.restore(store, it) } }, enabled = !busy) { Text(tr("Restore all")) }
                    Spacer(Modifier.weight(1f))
                    TextButton({ doomed = list }, enabled = !busy) { Text(tr("Empty"), color = danger()) }
                }
                LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(20.dp, 0.dp, 20.dp, 96.dp)) {
                    items(list, key = { it.path }) { e ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Icon(if (e.isDir) Icons.Filled.Folder else Icons.Filled.InsertDriveFile, null)
                                Column(Modifier.weight(1f)) {
                                    Text(e.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    val from = e.original.substringBeforeLast('/', "").ifEmpty { "/" }
                                    Text("$from · " + (if (e.isDir) tr("Folder") else fmtBytes(e.size)) + " · " +
                                        trf("%1\$d days left", e.daysLeft(System.currentTimeMillis())), style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            Row {
                                TextButton({ act(listOf(e), "Restored %1\$d item(s)") { Trash.restore(store, it) } }, enabled = !busy) { Text(tr("Restore")) }
                                TextButton({ doomed = listOf(e) }, enabled = !busy) { Text(tr("Delete forever"), color = danger()) }
                            }
                        }
                    }
                }
            }
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp))
    }
    doomed?.let { targets ->
        AlertDialog(onDismissRequest = { doomed = null },
            title = { Text(trf("Delete %1\$d item(s)?", targets.size)) },
            text = { Text(tr("This can't be undone.")) },
            confirmButton = { TextButton({ doomed = null; act(targets, "Deleted %1\$d items") { Trash.deleteForever(store, it) } }) { Text(tr("Delete forever"), color = danger()) } },
            dismissButton = { TextButton({ doomed = null }) { Text(tr("Cancel")) } })
    }
}
