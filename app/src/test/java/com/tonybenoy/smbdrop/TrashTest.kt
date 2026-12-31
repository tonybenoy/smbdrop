package com.tonybenoy.smbdrop

import com.tonybenoy.smbdrop.data.Destination
import com.tonybenoy.smbdrop.smb.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

/** In-memory stand-in for a share. Directories have a null body. */
private class FakeStore : TrashStore {
    val nodes = HashMap<String, String?>()
    var locked = emptySet<String>()

    fun file(path: String, body: String = "x") { mkdirs(path.substringBeforeLast('/', "")); nodes[path] = body }
    private fun under(p: String) = nodes.keys.filter { it == p || it.startsWith("$p/") }

    override fun list(path: String) = nodes.entries.filter { it.key.substringBeforeLast('/', "") == path }
        .map { RemoteEntry(it.key.substringAfterLast('/'), it.key, it.value == null, it.value?.length?.toLong() ?: 0, 0) }
    override fun exists(path: String) = path in nodes
    override fun mkdirs(path: String) {
        var cur = ""
        path.split('/').filter { it.isNotEmpty() }.forEach { cur = if (cur.isEmpty()) it else "$cur/$it"; nodes.putIfAbsent(cur, null) }
    }
    override fun rename(path: String, newPath: String, isDir: Boolean) {
        check(path !in locked) { "locked" }
        check(path in nodes && newPath !in nodes) { "can't rename $path" }
        under(path).forEach { nodes[newPath + it.removePrefix(path)] = nodes.remove(it) }
    }
    override fun delete(path: String, isDir: Boolean) { under(path).forEach { nodes.remove(it) } }
    override fun readText(path: String) = nodes[path]!!
    override fun writeText(path: String, text: String) { nodes[path] = text }
}

class TrashTest {
    private fun entry(path: String, isDir: Boolean = false) = RemoteEntry(path.substringAfterLast('/'), path, isDir, 1, 0)
    private val now = 1_700_000_000_000L

    @Test fun deleteAndRestoreKeepsOriginalFolders() {
        val s = FakeStore().apply { file("a/photo.jpg", "one"); file("b/photo.jpg", "two") }
        val moved = Trash.move(s, listOf(entry("a/photo.jpg"), entry("b/photo.jpg")), now)
        assertEquals(2, moved.items.size)
        assertFalse(s.exists("a/photo.jpg"))
        val listed = Trash.list(s)
        assertEquals(setOf("a/photo.jpg", "b/photo.jpg"), listed.map { it.original }.toSet())
        listed.forEach { Trash.restore(s, it) }
        assertEquals("one", s.nodes["a/photo.jpg"])
        assertEquals("two", s.nodes["b/photo.jpg"])
        assertTrue("empty batch is removed", s.list(TRASH).isEmpty())
    }

    @Test fun restoreNeverOverwrites() {
        val s = FakeStore().apply { file("a/n.txt", "old") }
        val item = Trash.move(s, listOf(entry("a/n.txt")), now).items.single()
        s.file("a/n.txt", "new")
        val target = Trash.restore(s, item)
        assertNotEquals("a/n.txt", target)
        assertEquals("new", s.nodes["a/n.txt"])
        assertEquals("old", s.nodes[target])
    }

    @Test fun foldersAndOddNamesSurvive() {
        val s = FakeStore().apply { file("Trip 100% +1/ünï.jpg", "p") }
        Trash.move(s, listOf(entry("Trip 100% +1", isDir = true)), now)
        val item = Trash.list(s).single()
        assertEquals("Trip 100% +1", item.original)
        Trash.restore(s, item)
        assertEquals("p", s.nodes["Trip 100% +1/ünï.jpg"])
    }

    @Test fun oneFailureDoesNotStopTheRest() {
        val s = FakeStore().apply { file("a"); file("b"); locked = setOf("a") }
        val moved = Trash.move(s, listOf(entry("a"), entry("b")), now)
        assertEquals(1, moved.failed)
        assertEquals(listOf("b"), moved.items.map { it.original })
        assertTrue(s.exists("a"))
    }

    @Test fun purgeOnlyRemovesOldBatches() {
        val s = FakeStore().apply { file("old"); file("new"); file("$TRASH/keepme/f") }
        Trash.move(s, listOf(entry("old")), now - Trash.KEEP_MS - 1)
        Trash.move(s, listOf(entry("new")), now - Trash.KEEP_MS + 1000)
        Trash.purgeExpired(s, now)
        assertEquals(listOf("new"), Trash.list(s).map { it.original })
        assertTrue("folders that aren't ours are left alone", s.exists("$TRASH/keepme/f"))
    }

    @Test fun itemsWithoutAnIndexAreStillListed() {
        val s = FakeStore().apply { file("$TRASH/$now/left.txt") }
        assertEquals("left.txt", Trash.list(s).single().original)
    }

    /** Delete "a" through [Deletions], optionally press Undo, and wait for the offer to end. */
    private fun deleteOne(keep: Boolean, undo: Boolean): FakeStore = runBlocking {
        val s = FakeStore().apply { file("a") }
        val scope = CoroutineScope(SupervisorJob())
        val deletions = Deletions(scope) { s }
        val d = Destination(nickname = "n", host = "h", share = "s", keepDeleted = keep)
        deletions.delete(d, if (undo) 60_000 else 50, { "Deleted" }) { Trash.move(it, listOf(entry("a"))) }.await()
        if (undo) deletions.offers.value.single().undo()
        withTimeout(5000) { scope.coroutineContext.job.children.toList().joinAll() }
        assertTrue(deletions.offers.first().isEmpty())
        scope.cancel()
        s
    }

    @Test fun expiredOfferRemovesForGoodWhenNotKept() {
        val s = deleteOne(keep = false, undo = false)
        assertFalse(s.exists("a"))
        assertTrue(Trash.list(s).isEmpty())
    }

    @Test fun expiredOfferKeepsTheFileWhenKept() {
        assertEquals(listOf("a"), Trash.list(deleteOne(keep = true, undo = false)).map { it.original })
    }

    @Test fun undoRestoresEvenWhenNotKept() {
        assertTrue(deleteOne(keep = false, undo = true).exists("a"))
    }
}
