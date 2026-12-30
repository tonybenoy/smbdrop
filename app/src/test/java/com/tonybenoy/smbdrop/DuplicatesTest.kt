package com.tonybenoy.smbdrop

import com.tonybenoy.smbdrop.smb.Duplicates
import com.tonybenoy.smbdrop.smb.RemoteEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class DuplicatesTest {
    private val big = ByteArray(200_000) { it.toByte() }
    private val content = mutableMapOf(
        "a.bin" to big, "x/copy.bin" to big.clone(), "late-difference.bin" to big.clone().also { it[199_999] = 1 },   // inside the last sample
        "s.txt" to "hello".toByteArray(), "x/s2.txt" to "hello".toByteArray(), "other.txt" to "world".toByteArray(),
        "empty1" to ByteArray(0), "empty2" to ByteArray(0),
    )
    private fun entry(path: String, size: Int = content.getValue(path).size) = RemoteEntry(path.substringAfterLast('/'), path, false, size.toLong(), 0)
    private fun find(files: List<RemoteEntry>, id: (RemoteEntry) -> Long = { 0 }) =
        Duplicates.find(files, ::reader, id).map { g -> g.map { it.path } }

    private var bytesRead = 0L
    private fun reader(e: RemoteEntry): Duplicates.Reader {
        val data = content.getValue(e.path)
        return object : Duplicates.Reader {
            override fun read(at: Long, buf: ByteArray, off: Int, len: Int): Int {
                if (at >= data.size) return -1
                val n = minOf(len, data.size - at.toInt())
                System.arraycopy(data, at.toInt(), buf, off, n); bytesRead += n
                return n
            }
            override fun close() {}
        }
    }

    @Test fun scanOnlySamplesAndFullCheckCatchesWhatItMisses() {
        // Differs between the samples: a likely duplicate, but not a real one.
        content["sneaky.bin"] = big.clone().also { it[80_000] = 1 }
        val files = listOf(entry("a.bin"), entry("x/copy.bin"), entry("sneaky.bin"))
        assertEquals(1, find(files).size)
        assertEquals(3L * 3 * Duplicates.SAMPLE, bytesRead)
        assertEquals(listOf("x/copy.bin"), Duplicates.confirm(files[0], files.drop(1), ::reader).map { it.path })
        assertEquals(emptyList<RemoteEntry>(), Duplicates.confirm(entry("a.bin", 200_001), files.drop(1), ::reader))
    }

    @Test fun onlyIdenticalContentIsGroupedBiggestFirst() =
        assertEquals(listOf(listOf("a.bin", "x/copy.bin"), listOf("s.txt", "x/s2.txt")), find(content.keys.map { entry(it) }))

    @Test fun twoPathsToOneFileAreNotDuplicates() =
        assertEquals(emptyList<List<String>>(), find(listOf(entry("a.bin"), entry("x/copy.bin"))) { 7 })

    @Test fun filesShorterThanListedOrUnreadableAreSkipped() {
        assertEquals(emptyList<List<String>>(), find(listOf(entry("s.txt", 9), entry("x/s2.txt", 9))))
        assertEquals(emptyList<List<String>>(), find(listOf(entry("s.txt"), RemoteEntry("gone", "gone", false, 5, 0))))
    }
}
