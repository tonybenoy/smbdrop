package com.tonybenoy.smbdrop.transfer

import com.tonybenoy.smbdrop.ui.tr
import com.tonybenoy.smbdrop.ui.trf

import android.app.Notification
import android.content.ContentValues
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.tonybenoy.smbdrop.App
import com.tonybenoy.smbdrop.R
import com.tonybenoy.smbdrop.data.*
import com.tonybenoy.smbdrop.routing.Names
import com.tonybenoy.smbdrop.smb.SmbConn
import com.tonybenoy.smbdrop.smb.SmbError
import com.tonybenoy.smbdrop.smb.toSmbError
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest

class TransferWorker(private val ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    private val app = ctx.applicationContext as App
    private val dao get() = app.db.transfers()
    private val claim = Mutex()
    private var done = 0
    private var failed = 0

    override suspend fun getForegroundInfo() = info(tr("Preparing transfers…"), 0, 0)

    private fun info(text: String, p: Int, max: Int): ForegroundInfo {
        val n: Notification = NotificationCompat.Builder(ctx, App.CH_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("SMB Drop")
            .setContentText(text).setOngoing(true).setOnlyAlertOnce(true)
            .setProgress(max, p, max == 0).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(1, n)
    }

    override suspend fun doWork(): Result {
        val s0 = app.prefs.get()
        try { setForeground(info(tr("Starting…"), 0, 0)) } catch (_: Exception) {}
        while (true) {
            done = 0; failed = 0
            val s = app.prefs.get()
            coroutineScope {
                repeat(s.concurrency.coerceIn(1, 4)) { launch(Dispatchers.IO) { loop() } }
            }
            if (dao.runnableCount() == 0 || runnable() == null) break
        }
        if (done + failed > 0 && s0.notifyDone) summary()
        return Result.success()
    }

    /** The next item allowed to run under the current conditions. */
    private suspend fun runnable(): TransferItem? {
        val s = app.prefs.get()
        return dao.queuedKinds()
            .filter { Conditions.blocker(ctx, s, it.mobileOk, it.needsCharging, it.backup) == null }
            .mapNotNull { dao.firstQueued(it.mobileOk, it.needsCharging, it.backup) }
            .minWithOrNull(compareByDescending<TransferItem> { it.priority }.thenBy { it.id })
    }

    private suspend fun nextItem(): TransferItem? = claim.withLock {
        val it = runnable() ?: return null
        dao.setState(it.id, TState.ACTIVE)
        it.copy(state = TState.ACTIVE)
    }

    private suspend fun loop() {
        while (true) {
            if (isStopped) return
            val item = nextItem() ?: return
            try {
                setForeground(info("${item.name}", 0, 0))
                // A pooled SMB session can be closed under us (idle timeout, network change, another transfer reconnecting): reconnect and resume.
                var tries = 0
                while (true) {
                    try { when (item.direction) { "up" -> upload(item); "down" -> download(item); else -> copy(item) }; break }
                    catch (e: Exception) { if (e is CancellationException || e is PausedException || !isClosed(e) || tries++ >= 2) throw e; app.pool.drop(item.destinationId) }
                }
            } catch (e: CancellationException) {
                dao.setState(item.id, TState.QUEUED); throw e
            } catch (e: Exception) {
                handleError(item, e)
            }
            dao.forgetSecrets()
        }
    }

    private suspend fun handleError(item: TransferItem, e: Exception) {
        if (e is PausedException) return
        val err = when (e) {
            is BadPassword, is BadFile -> SmbError.Protocol(e.message!!)
            else -> e.toSmbError()
        }
        val cur = dao.get(item.id) ?: return
        if (cur.state == TState.PAUSED) return
        val attempts = cur.attempts + 1
        val retryable = err.retryable || isClosed(e)
        if (retryable && attempts < 4) {
            dao.update(cur.copy(attempts = attempts, state = TState.WAITING, error = err.userMessage))
            app.pool.drop(item.destinationId)
            // back-off: 30 s, 2 min, 10 min, then wait for a network change
            val wait = listOf(30_000L, 120_000L, 600_000L)[attempts - 1]
            app.scope.launch { delay(wait); dao.wakeWaitingOne(item.id); Scheduler.kick(ctx) }
        } else {
            failed++
            dao.update(cur.copy(attempts = attempts, state = if (retryable) TState.WAITING else TState.FAILED, error = err.userMessage))
            if (app.prefs.get().notifyErrors && !retryable) notifyError(item, err)
        }
    }

    private fun isClosed(e: Throwable) = e is IllegalStateException || (e.message ?: "").contains("closed", ignoreCase = true)

    private class PausedException : Exception()

    private suspend fun checkPaused(id: Long) {
        val st = dao.stateOf(id)
        if (st != TState.ACTIVE) throw PausedException()
    }

    private fun openSource(uri: Uri, offset: Long): Pair<java.io.InputStream, Long> {
        val pfd = ctx.contentResolver.openFileDescriptor(uri, "r")
        if (pfd != null) {
            val fis = FileInputStream(pfd.fileDescriptor)
            return try {
                fis.channel.position(offset)
                object : java.io.FilterInputStream(fis) { override fun close() { super.close(); pfd.close() } } to pfd.statSize
            } catch (e: Exception) {
                fis.close(); pfd.close(); fallbackStream(uri, offset)
            }
        }
        return fallbackStream(uri, offset)
    }

    private fun fallbackStream(uri: Uri, offset: Long): Pair<java.io.InputStream, Long> {
        val i = ctx.contentResolver.openInputStream(uri) ?: throw SmbError.Gone()
        var left = offset
        while (left > 0) { val n = i.skip(left); if (n <= 0) break; left -= n }
        return i to -1L
    }

    private suspend fun upload(item0: TransferItem) {
        var item = item0
        val dest = dao.let { app.db.destinations().get(item.destinationId) } ?: throw SmbError.Gone()
        val uri = Uri.parse(item.sourceUri)
        val settings = app.prefs.get()
        val conn = app.pool.get(dest)
        val dir = item.targetPath.substringBeforeLast('/', "")
        val name = item.targetPath.substringAfterLast('/')
        val partPath = (if (dir.isEmpty()) "" else "$dir/") + name + ".smbdrop-part"

        // Resolve the conflict only on the first attempt of an item.
        var finalName = name
        if (item.bytesDone == 0L) {
            val exists = withContext(Dispatchers.IO) { conn.mkdirs(dir); conn.fileExists(item.targetPath) }
            if (exists) when (item.conflict) {
                "SKIP" -> { dao.setState(item.id, TState.DONE); done++; return }
                "KEEP_BOTH" -> {
                    var n = 2
                    while (conn.fileExists((if (dir.isEmpty()) "" else "$dir/") + Names.numbered(name, n))) n++
                    finalName = Names.numbered(name, n)
                }
            }
        } else finalName = item.targetPath.substringAfterLast('/')
        var finalPath = (if (dir.isEmpty()) "" else "$dir/") + finalName
        var alreadyThere = false

        // Never fall back to plain text: without the password the upload fails.
        val password = passwordFor(item, dest)

        // The real part-file size on the server wins over our saved counter.
        val remotePart = if (conn.fileExists(partPath)) conn.size(partPath) else 0L
        val input: InputStream
        val total: Long
        var offset: Long
        var plainSize = -1L
        if (password == null) {
            val (src, srcSize) = readSource(uri, remotePart)
            input = src; total = if (item.size > 0) item.size else srcSize; offset = remotePart
        } else {
            plainSize = exactSize(uri)
            val plan = encryptFrom(conn, uri, partPath, remotePart, item.encFormat, password, Lock.plainName(finalName), plainSize)
            input = plan.stream; offset = plan.offset; total = plan.key.cipherSize(plainSize)
        }
        if (total in 1 until offset) { input.close(); return restartFromZero(item) }

        input.use { inp ->
            val file = conn.openWrite(partPath, truncate = offset == 0L)
            file.use { f ->
                val buf = ByteArray(1 shl 20)
                var lastSave = offset
                var lastTick = System.currentTimeMillis(); var tickBytes = offset
                var speed = 0L
                var counter = 0
                while (true) {
                    val n = withContext(Dispatchers.IO) { inp.read(buf) }
                    if (n < 0) break
                    f.write(buf, offset, 0, n)
                    offset += n
                    if (++counter % 4 == 0) checkPaused(item.id)
                    val now = System.currentTimeMillis()
                    if (now - lastTick >= 1000) {
                        speed = (offset - tickBytes) * 1000 / (now - lastTick)
                        lastTick = now; tickBytes = offset
                        dao.progress(item.id, offset, speed)
                        if (settings.notifyProgress) setForeground(info("${item.name} · ${fmt(speed)}/s", ((offset * 100) / maxOf(total, 1)).toInt(), 100))
                    }
                    if (offset - lastSave >= 4L shl 20) { dao.progress(item.id, offset, speed); lastSave = offset }
                }
                f.flush()
                dao.progress(item.id, offset, 0)
                val remoteSize = f.fileInformation.standardInformation.endOfFile
                if (remoteSize != offset) throw SmbError.Protocol("Size mismatch after upload")
                if (item.conflict == "REPLACE" && conn.fileExists(finalPath)) conn.delete(finalPath, false)
                else if (item.conflict != "REPLACE" && conn.fileExists(finalPath)) {
                    // Resumed upload whose target appeared meanwhile (e.g. an earlier attempt finished its rename as the connection dropped).
                    // Encrypted files of equal length can differ (another password), so their headers, with the random salt, must match too.
                    if (conn.size(finalPath) == offset && (password == null || conn.openRead(finalPath).use { head(it) }.contentEquals(head(f)))) alreadyThere = true
                    else if (item.conflict == "SKIP") alreadyThere = true
                    else { var n = 2; val base = if (dir.isEmpty()) "" else "$dir/"; while (conn.fileExists(base + Names.numbered(name, n))) n++; finalPath = base + Names.numbered(name, n) }
                }
                if (!alreadyThere) conn.renameOpen(f, finalPath, item.conflict == "REPLACE")
            }
            if (alreadyThere) runCatching { conn.delete(partPath, false) }
        }
        if (settings.verifyHash && offset < 200L shl 20) verifyHash(conn, uri, finalPath, item.encFormat, password)

        dao.update((dao.get(item.id) ?: item).copy(state = TState.DONE, bytesDone = offset, size = offset, error = null,
            targetPath = finalPath, speed = 0))
        item.sourceKey?.let {
            app.db.uploaded().put(UploadedFile(it, if (password == null) offset else plainSize, item.sourceModified, finalPath, dest.id, sourceUri = item.sourceUri))
        }
        if (item.uriIsTemp()) runCatching { java.io.File(uri.path!!).delete() }
        done++
    }

    private fun passwordFor(item: TransferItem, dest: Destination): String? =
        if (item.encFormat.isEmpty()) null
        else Crypto.decrypt(item.secret.ifEmpty { dest.encSecret }).ifEmpty { throw SmbError.Protocol(NO_PASSWORD) }

    private fun readSource(uri: Uri, offset: Long) =
        try { openSource(uri, offset) } catch (e: Exception) { throw SmbError.Protocol("Couldn't read the shared file") }

    /** The ZIP header states the size up front, so a size remembered from queueing time is not good enough. */
    private fun exactSize(uri: Uri): Long {
        val (input, size) = readSource(uri, 0)
        return input.use { s ->
            if (size >= 0) return@use size
            val buf = ByteArray(1 shl 18); var n = 0L
            while (true) { val r = s.read(buf); if (r < 0) break; n += r }
            n
        }
    }

    private fun head(f: com.hierynomus.smbj.share.File) = ByteArray(256).also { f.read(it, 0, 0, it.size) }

    private class Plan(val key: LockKey, val stream: InputStream, val offset: Long)

    /**
     * Continues an interrupted encrypted upload: rebuilds the stream from the key in the part file's header and skips what
     * the server already has. Starts over with a new key if the last stored block differs (other password, changed source).
     */
    private fun encryptFrom(conn: SmbConn, uri: Uri, partPath: String, remotePart: Long, format: String, password: String, name: String, size: Long): Plan {
        if (remotePart > 0) conn.openRead(partPath).use { f ->
            fun remote(at: Long, n: Int): ByteArray {
                val b = ByteArray(n); var got = 0
                while (got < n) { val r = f.read(b, at + got, got, n - got); if (r <= 0) break; got += r }
                return b.copyOf(got)
            }
            val key = try { Lock.readKey(format, remote(0, minOf(remotePart, Lock.HEADER_MAX.toLong()).toInt()).inputStream(), password) }
                catch (e: BadFile) { null } catch (e: BadPassword) { null }
            if (key != null && key.fits(size) && remotePart <= key.cipherSize(size)) {
                val stream = key.encrypting(readSource(uri, 0).first)
                val tail = minOf(remotePart, 1L shl 16).toInt()
                val buf = ByteArray(1 shl 18); var skip = remotePart - tail
                while (skip > 0) { val n = stream.read(buf, 0, minOf(skip, buf.size.toLong()).toInt()); if (n < 0) break; skip -= n }
                val expected = ByteArray(tail)
                if (skip == 0L && Age.fill(stream, expected, 0) == tail && expected.contentEquals(remote(remotePart - tail, tail)))
                    return Plan(key, stream, remotePart)
                stream.close()
            }
        }
        val key = Lock.newKey(format, password, name, size)
        return Plan(key, key.encrypting(readSource(uri, 0).first), 0)
    }

    private fun TransferItem.uriIsTemp() = sourceUri.startsWith("file:") && (sourceUri.contains("/cache/") || sourceUri.contains("/staging/"))

    private suspend fun restartFromZero(item: TransferItem) {
        val dest = app.db.destinations().get(item.destinationId) ?: return
        val part = item.targetPath + ".smbdrop-part"
        runCatching { app.pool.get(dest).delete(part, false) }
        dao.update(item.copy(bytesDone = 0, state = TState.QUEUED))
    }

    private fun verifyHash(conn: SmbConn, uri: Uri, remote: String, format: String, password: String?) {
        val a = MessageDigest.getInstance("SHA-256"); val b = MessageDigest.getInstance("SHA-256")
        ctx.contentResolver.openInputStream(uri)?.use { s -> val buf = ByteArray(1 shl 18); while (true) { val n = s.read(buf); if (n < 0) break; a.update(buf, 0, n) } }
        conn.openRead(remote).use { f -> (if (password == null) f.inputStream else Lock.decrypting(format, f.inputStream, password)).use { s -> val buf = ByteArray(1 shl 18); while (true) { val n = s.read(buf); if (n < 0) break; b.update(buf, 0, n) } } }
        if (!a.digest().contentEquals(b.digest())) throw SmbError.Protocol("Checksum mismatch after upload")
    }

    private suspend fun download(item: TransferItem) {
        val dest = app.db.destinations().get(item.destinationId) ?: throw SmbError.Gone()
        val conn = app.pool.get(dest)
        val password = passwordFor(item, dest)
        val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(Names.ext(item.name)) ?: "application/octet-stream"
        val out: java.io.OutputStream
        var finish: () -> Unit = {}
        var discard: () -> Unit = {}
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, item.name); put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val u = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw SmbError.Permission()
            out = ctx.contentResolver.openOutputStream(u)!!
            discard = { ctx.contentResolver.delete(u, null, null) }
            finish = { ctx.contentResolver.update(u, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) }
        } else {
            val d = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS).also { it.mkdirs() }
            val target = java.io.File(d, item.name)
            out = target.outputStream()
            discard = { target.delete() }
        }
        var offset = 0L
        if (password != null) try {
            out.use { o ->
                conn.openRead(item.sourceUri).use { f ->
                    Lock.decrypting(item.encFormat, f.inputStream, password).use { plain ->
                        val buf = ByteArray(1 shl 16); var tick = System.currentTimeMillis(); var tb = 0L; var c = 0
                        while (true) {
                            val n = plain.read(buf)
                            if (n < 0) break
                            o.write(buf, 0, n); offset += n
                            if (++c % 64 == 0) checkPaused(item.id)
                            val now = System.currentTimeMillis()
                            if (now - tick >= 1000) { dao.progress(item.id, offset, (offset - tb) * 1000 / (now - tick)); tick = now; tb = offset }
                        }
                    }
                }
            }
        } catch (e: Exception) { runCatching(discard); throw e }   // nothing half-decrypted or unverified stays on the phone
        else out.use { o ->
            conn.openRead(item.sourceUri).use { f ->
                val total = f.fileInformation.standardInformation.endOfFile
                val buf = ByteArray(1 shl 20); var tick = System.currentTimeMillis(); var tb = 0L; var c = 0
                while (true) {
                    val n = f.read(buf, offset, 0, buf.size)
                    if (n <= 0) break
                    o.write(buf, 0, n); offset += n
                    if (++c % 4 == 0) checkPaused(item.id)
                    val now = System.currentTimeMillis()
                    if (now - tick >= 1000) { dao.progress(item.id, offset, (offset - tb) * 1000 / (now - tick)); tick = now; tb = offset }
                }
                if (offset != total) throw SmbError.Network("Download incomplete")
            }
        }
        finish()
        dao.update((dao.get(item.id) ?: item).copy(state = TState.DONE, bytesDone = offset, size = offset, speed = 0))
        done++
    }

    /** Server-to-server copy: stream from the source share straight into the target share (resumable via the part file). */
    private suspend fun copy(item: TransferItem) {
        val (sid, spath) = item.sourceUri.split('|', limit = 2).let { it[0].toLong() to it[1] }
        val src = app.db.destinations().get(sid) ?: throw SmbError.Gone()
        val dst = app.db.destinations().get(item.destinationId) ?: throw SmbError.Gone()
        val sc = app.pool.get(src); val dc = app.pool.get(dst)
        val dir = item.targetPath.substringBeforeLast('/', "")
        val name = item.targetPath.substringAfterLast('/')
        val prefix = if (dir.isEmpty()) "" else "$dir/"
        var finalName = name
        withContext(Dispatchers.IO) { dc.mkdirs(dir) }
        if (item.bytesDone == 0L && dc.fileExists(item.targetPath)) when (item.conflict) {
            "SKIP" -> { dao.setState(item.id, TState.DONE); done++; return }
            "KEEP_BOTH" -> { var n = 2; while (dc.fileExists(prefix + Names.numbered(name, n))) n++; finalName = Names.numbered(name, n) }
        }
        val finalPath = prefix + finalName
        val partPath = "$prefix$finalName.smbdrop-part"
        var offset = if (dc.fileExists(partPath)) dc.size(partPath) else 0L
        val input = sc.openRead(spath)
        input.use { sf ->
            val total = sf.fileInformation.standardInformation.endOfFile
            if (offset > total) offset = 0
            dc.openWrite(partPath).use { out ->
                val buf = ByteArray(1 shl 20); var tick = System.currentTimeMillis(); var tb = offset; var c = 0; var speed = 0L
                while (true) {
                    val n = withContext(Dispatchers.IO) { sf.read(buf, offset, 0, buf.size) }
                    if (n <= 0) break
                    out.write(buf, offset, 0, n); offset += n
                    if (++c % 4 == 0) checkPaused(item.id)
                    val now = System.currentTimeMillis()
                    if (now - tick >= 1000) { speed = (offset - tb) * 1000 / (now - tick); tick = now; tb = offset; dao.progress(item.id, offset, speed)
                        setForeground(info("${item.name} · ${fmt(speed)}/s", ((offset * 100) / maxOf(total, 1)).toInt(), 100)) }
                }
                out.flush()
                if (out.fileInformation.standardInformation.endOfFile != total || offset != total) throw SmbError.Protocol("Size mismatch after upload")
                if (item.conflict == "REPLACE" && dc.fileExists(finalPath)) dc.delete(finalPath, false)
                dc.renameOpen(out, finalPath, item.conflict == "REPLACE")
            }
        }
        dao.update((dao.get(item.id) ?: item).copy(state = TState.DONE, bytesDone = offset, size = offset, error = null, targetPath = finalPath, speed = 0))
        done++
    }

    private fun summary() {
        val n = NotificationCompat.Builder(ctx, App.CH_DONE).setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(tr("Transfers finished")).setContentText(trf("%1\$d done", done) + if (failed > 0) ", " + trf("%1\$d failed", failed) else "")
            .setAutoCancel(true).build()
        runCatching { androidx.core.app.NotificationManagerCompat.from(ctx).notify(2, n) }
    }

    private fun notifyError(item: TransferItem, e: SmbError) {
        val n = NotificationCompat.Builder(ctx, App.CH_ERROR).setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(trf("Couldn't send %1\$s", item.name)).setContentText(tr(e.userMessage) + (e.fix?.let { " · " + tr(it) } ?: ""))
            .setAutoCancel(true).build()
        runCatching { androidx.core.app.NotificationManagerCompat.from(ctx).notify(1000 + item.id.toInt(), n) }
    }

    companion object {
        private const val NO_PASSWORD = "No saved encryption password. Add one in the settings, or share the file again."

        fun fmt(b: Long): String = when {
            b >= 1L shl 30 -> "%.1f GB".format(b / 1073741824.0)
            b >= 1L shl 20 -> "%.1f MB".format(b / 1048576.0)
            b >= 1L shl 10 -> "%.0f KB".format(b / 1024.0)
            else -> "$b B"
        }
    }
}
