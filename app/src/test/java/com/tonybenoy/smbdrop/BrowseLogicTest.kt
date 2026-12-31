package com.tonybenoy.smbdrop

import com.tonybenoy.smbdrop.discovery.WakeOnLan
import com.tonybenoy.smbdrop.smb.*
import org.junit.Assert.*
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

class BrowseLogicTest {
    private fun e(name: String, size: Long = 0, modified: Long = 0, dir: Boolean = false) = RemoteEntry(name, name, dir, size, modified)
    private fun names(by: SortBy, desc: Boolean, vararg entries: RemoteEntry) = Sorting.sort(entries.toList(), by, desc).map { it.name }

    @Test fun numbersSortByValue() {
        assertEquals(listOf("img2", "IMG10", "img100"), names(SortBy.NAME, false, e("img100"), e("IMG10"), e("img2")))
    }

    @Test fun foldersStayFirstInBothDirections() {
        val all = arrayOf(e("a.txt"), e("z", dir = true), e("b.txt"))
        assertEquals(listOf("z", "a.txt", "b.txt"), names(SortBy.NAME, false, *all))
        assertEquals(listOf("z", "b.txt", "a.txt"), names(SortBy.NAME, true, *all))
    }

    @Test fun sizeDateAndType() {
        assertEquals(listOf("big", "small"), names(SortBy.SIZE, true, e("small", size = 1), e("big", size = 9)))
        assertEquals(listOf("old", "new"), names(SortBy.DATE, false, e("new", modified = 9), e("old", modified = 1)))
        assertEquals(listOf("b.jpg", "a.pdf", "c.pdf"), names(SortBy.TYPE, false, e("c.pdf"), e("a.pdf"), e("b.jpg")))
    }

    @Test fun macAddresses() {
        val want = byteArrayOf(0xaa.toByte(), 0xbb.toByte(), 0xcc.toByte(), 1, 2, 3)
        for (s in listOf("aa:bb:cc:01:02:03", "AA-BB-CC-01-02-03", "aabbcc010203")) assertArrayEquals(want, WakeOnLan.parse(s))
        for (s in listOf("", "aa:bb:cc:01:02", "aa:bb-cc:01:02:03", "gg:bb:cc:01:02:03")) assertNull(s, WakeOnLan.parse(s))
    }

    @Test fun magicPacketIsSent() {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 3000
            assertTrue(WakeOnLan.send("aa:bb:cc:01:02:03", listOf(server.localAddress), listOf(server.localPort)))
            val got = DatagramPacket(ByteArray(200), 200).also { server.receive(it) }
            assertEquals(102, got.length)
            assertArrayEquals(WakeOnLan.packet(WakeOnLan.parse("aabbcc010203")!!), got.data.copyOf(got.length))
        }
    }

    @Test fun transientServerStatusesAreRetried() {
        assertTrue(errorForStatus(0xC0000043L)!!.retryable)
        assertTrue(errorForStatus(0xC000020CL)!!.retryable)
        assertFalse(errorForStatus(0xC0000044L)!!.retryable)
        assertFalse(errorForStatus(0xC0000022L)!!.retryable)
        assertNull(errorForStatus(0xC0000001L))
    }
}
