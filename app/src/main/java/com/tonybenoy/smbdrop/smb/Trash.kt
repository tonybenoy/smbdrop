package com.tonybenoy.smbdrop.smb

import com.tonybenoy.smbdrop.routing.Names
import java.net.URLDecoder
import java.net.URLEncoder

/** The server operations the trash needs, so its logic can be tested without a server. */
interface TrashStore {
    fun list(path: String): List<RemoteEntry>
    fun exists(path: String): Boolean
    fun mkdirs(path: String)
    fun rename(path: String, newPath: String, isDir: Boolean)
    fun delete(path: String, isDir: Boolean)
    fun readText(path: String): String
    fun writeText(path: String, text: String)
}

/** One entry of "Recently deleted". [path] is where it is now, [original] where it came from. */
data class Deleted(
    val path: String, val original: String, val isDir: Boolean, val size: Long, val deletedAt: Long,
) {
    val name get() = original.substringAfterLast('/')
    val batch get() = path.substringBeforeLast('/')
    fun daysLeft(now: Long) = ((deletedAt + Trash.KEEP_MS - now + Trash.DAY_MS - 1) / Trash.DAY_MS).coerceAtLeast(0).toInt()
}

/**
 * Deleted items live in `.smbdrop-trash/<time>/<n>-<name>`. Each batch folder has an index
 * that records where every item came from. It is written before anything moves, so an
 * interrupted delete can still be restored.
 */
object Trash {
    const val DAY_MS = 86_400_000L
    const val KEEP_DAYS = 30
    const val KEEP_MS = KEEP_DAYS * DAY_MS
    private const val INDEX = ".index"

    class Moved(val items: List<Deleted>, val failed: Int)

    /** Move [entries] into a new batch. A failure on one item does not stop the others. */
    fun move(s: TrashStore, entries: List<RemoteEntry>, now: Long = System.currentTimeMillis()): Moved {
        if (entries.isEmpty()) return Moved(emptyList(), 0)
        var stamp = now
        while (s.exists("$TRASH/$stamp")) stamp++
        val batch = "$TRASH/$stamp"
        s.mkdirs(batch)
        s.writeText("$batch/$INDEX", entries.withIndex().joinToString("") { (n, e) ->
            "${encode("$n-${e.name}")}\t${encode(e.path)}\n"
        })
        val moved = ArrayList<Deleted>()
        var failed = 0
        entries.forEachIndexed { n, e ->
            val to = "$batch/$n-${e.name}"
            try { s.rename(e.path, to, e.isDir); moved += Deleted(to, e.path, e.isDir, e.size, stamp) }
            catch (ex: Exception) { failed++ }
        }
        if (moved.isEmpty()) runCatching { dropIfEmpty(s, batch) }
        return Moved(moved, failed)
    }

    /** Everything that can be restored, newest first. */
    fun list(s: TrashStore): List<Deleted> {
        if (!s.exists(TRASH)) return emptyList()
        return batches(s).flatMap { (time, folder) ->
            val index = runCatching { index(s.readText("$folder/$INDEX")) }.getOrDefault(emptyMap())
            // Items without an index entry (left by an older version) restore to the top of the share.
            s.list(folder).filter { it.name != INDEX }.map { Deleted(it.path, index[it.name] ?: it.name, it.isDir, it.size, time) }
        }.sortedByDescending { it.deletedAt }
    }

    /** Put an item back and return where it went. An existing file there is never overwritten. */
    fun restore(s: TrashStore, d: Deleted): String {
        val dir = d.original.substringBeforeLast('/', "")
        if (dir.isNotEmpty()) s.mkdirs(dir)
        var target = d.original
        var n = 2
        while (s.exists(target)) target = listOf(dir, Names.numbered(d.name, n++)).filter { it.isNotEmpty() }.joinToString("/")
        s.rename(d.path, target, d.isDir)
        runCatching { dropIfEmpty(s, d.batch) }
        return target
    }

    fun deleteForever(s: TrashStore, d: Deleted) {
        s.delete(d.path, d.isDir)
        runCatching { dropIfEmpty(s, d.batch) }
    }

    /** Remove batches older than [KEEP_DAYS] days. */
    fun purgeExpired(s: TrashStore, now: Long = System.currentTimeMillis()) {
        if (!s.exists(TRASH)) return
        batches(s).filter { now - it.first > KEEP_MS }.forEach { runCatching { s.delete(it.second, true) } }
    }

    /** Only folders named by a timestamp are ours; anything else is left alone. */
    private fun batches(s: TrashStore): List<Pair<Long, String>> =
        s.list(TRASH).filter { it.isDir }.mapNotNull { e -> e.name.toLongOrNull()?.let { it to e.path } }

    private fun dropIfEmpty(s: TrashStore, batch: String) {
        if (s.list(batch).all { it.name == INDEX }) s.delete(batch, true)
    }

    private fun index(text: String): Map<String, String> = text.lineSequence().mapNotNull { line ->
        val parts = line.split('\t')
        if (parts.size == 2) decode(parts[0]) to decode(parts[1]) else null
    }.toMap()

    private fun encode(v: String) = URLEncoder.encode(v, "UTF-8")
    private fun decode(v: String) = URLDecoder.decode(v, "UTF-8")
}
