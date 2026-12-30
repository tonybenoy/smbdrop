package com.tonybenoy.smbdrop.smb

import java.security.MessageDigest

/**
 * Finds duplicate files. [find] only samples each file, so it is fast and its groups are *likely* duplicates.
 * [confirm] reads files in full and must pass before anything is removed.
 */
object Duplicates {
    const val SAMPLE = 64 * 1024

    interface Reader : AutoCloseable {
        /** Returns the number of bytes read into [buf], or -1 / 0 at the end of the file. */
        fun read(at: Long, buf: ByteArray, off: Int, len: Int): Int
    }

    /** What [find] reads of a file: all of a small one, else the start, the middle and the end. */
    private fun ranges(size: Long): List<Pair<Long, Long>> =
        if (size <= 3L * SAMPLE) listOf(0L to size)
        else listOf(0L, (size - SAMPLE) / 2, size - SAMPLE).map { it to SAMPLE.toLong() }

    fun sampleBytes(size: Long) = ranges(size).sumOf { it.second }

    /** Hash of the given ranges, or null if the file can't be read or is shorter than expected. */
    private fun hash(
        f: RemoteEntry, ranges: List<Pair<Long, Long>>, open: (RemoteEntry) -> Reader, check: () -> Unit, read: (Int) -> Unit,
    ): String? = try {
        val sha = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 20)
        open(f).use { r ->
            var complete = true
            for ((start, length) in ranges) {
                var done = 0L
                while (done < length) {
                    check()
                    val n = r.read(start + done, buf, 0, minOf(buf.size.toLong(), length - done).toInt())
                    if (n <= 0) break
                    sha.update(buf, 0, n); done += n; read(n)
                }
                if (done != length) complete = false
            }
            if (complete) sha.digest().joinToString("") { "%02x".format(it) } else null
        }
    } catch (e: java.util.concurrent.CancellationException) { throw e } catch (e: Exception) { null }

    /**
     * Groups of likely identical files, biggest space saving first.
     * [fileId] is the server's identity for a file (0 if it has none): two paths to one file are not two copies.
     * [check] throws to cancel. [progress] counts bytes.
     */
    fun find(
        files: List<RemoteEntry>, open: (RemoteEntry) -> Reader, fileId: (RemoteEntry) -> Long,
        check: () -> Unit = {}, progress: (done: Long, total: Long) -> Unit = { _, _ -> },
    ): List<List<RemoteEntry>> {
        val sameSize = files.filter { !it.isDir && it.size > 0 }.groupBy { it.size }.values.filter { it.size > 1 }
        val total = sameSize.sumOf { g -> g.size * sampleBytes(g[0].size) }
        var done = 0L
        val out = ArrayList<List<RemoteEntry>>()
        for (group in sameSize) {
            val ranges = ranges(group[0].size)
            val matches = group.mapNotNull { f -> check(); hash(f, ranges, open, check) { done += it; progress(done, total) }?.let { it to f } }
                .groupBy({ it.first }, { it.second }).values.filter { it.size > 1 }
            for (same in matches) {
                val seen = HashSet<Long>()
                val distinct = same.filter { f -> val id = runCatching { fileId(f) }.getOrNull(); id != null && (id == 0L || seen.add(id)) }
                if (distinct.size > 1) out += distinct.sortedWith(compareBy({ it.path.count { c -> c == '/' } }, { it.modified }, { it.path }))
            }
        }
        return out.sortedByDescending { it[0].size * (it.size - 1) }
    }

    /** The [candidates] whose whole content equals that of [keep]. Empty if [keep] can't be read in full. */
    fun confirm(
        keep: RemoteEntry, candidates: List<RemoteEntry>, open: (RemoteEntry) -> Reader,
        check: () -> Unit = {}, read: (Int) -> Unit = {},
    ): List<RemoteEntry> {
        val wanted = hash(keep, listOf(0L to keep.size), open, check, read) ?: return emptyList()
        return candidates.filter { it.path != keep.path && it.size == keep.size && hash(it, listOf(0L to it.size), open, check, read) == wanted }
    }
}
