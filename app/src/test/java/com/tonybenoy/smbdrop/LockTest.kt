package com.tonybenoy.smbdrop

import com.tonybenoy.smbdrop.data.Age
import com.tonybenoy.smbdrop.data.BadFile
import com.tonybenoy.smbdrop.data.BadPassword
import com.tonybenoy.smbdrop.data.Lock
import com.tonybenoy.smbdrop.data.LockKey
import com.tonybenoy.smbdrop.data.ZipAes
import com.tonybenoy.smbdrop.routing.Names
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.random.Random

class LockTest {
    private val sizes = listOf(0, 1, Age.CHUNK - 1, Age.CHUNK, Age.CHUNK + 1, Age.CHUNK * 3, Age.CHUNK * 3 + 5)
    private val formats = listOf(Lock.AGE, Lock.ZIP)
    private val pw = "correct horse"
    private fun data(n: Int) = Random(n).nextBytes(n)
    private fun key(f: String, n: Int): LockKey = if (f == Lock.AGE) Age.newKey(pw, logN = 10) else ZipAes.newKey(pw, "a.jpg", n.toLong())
    private fun encrypt(key: LockKey, plain: ByteArray) = key.encrypting(ByteArrayInputStream(plain)).readBytes()
    private fun decrypt(f: String, c: ByteArray, password: String = pw) = Lock.decrypting(f, ByteArrayInputStream(c), password).readBytes()

    @Test fun roundTripSizeAndDetection() {
        for (f in formats) for (n in sizes) {
            val key = key(f, n); val c = encrypt(key, data(n))
            assertEquals(key.cipherSize(n.toLong()), c.size.toLong())
            assertEquals(f, Lock.detect(c.copyOf(minOf(c.size, Lock.HEADER_MAX))))
            assertArrayEquals(data(n), decrypt(f, c))
        }
    }

    /** Resume regenerates the file from the key in its header, so that must give the same bytes. */
    @Test fun keyFromHeaderReproducesTheFile() {
        for (f in formats) {
            val plain = data(200_000); val c = encrypt(key(f, plain.size), plain)
            val again = Lock.readKey(f, ByteArrayInputStream(c.copyOf(Lock.HEADER_MAX)), pw)
            assertArrayEquals(c, encrypt(again, plain))
        }
    }

    @Test fun rejectsWrongPasswordTamperingAndTruncation() {
        for (f in formats) {
            val c = encrypt(key(f, 200_000), data(200_000))
            assertThrows(BadPassword::class.java) { decrypt(f, c, "correct horsf") }
            assertThrows(BadFile::class.java) { decrypt(f, c.copyOf(c.size / 2)) }
            assertThrows(BadFile::class.java) { decrypt(f, c.clone().also { it[1000] = (it[1000] + 1).toByte() }) }
            assertThrows(BadFile::class.java) { decrypt(f, "hello\n".toByteArray()) }
        }
    }

    @Test fun ordinaryZipIsNotOurs() {
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { it.putNextEntry(java.util.zip.ZipEntry("x")); it.write(1) }
        assertNull(Lock.detect(out.toByteArray()))
    }

    @Test fun numberingKeepsTheRealExtension() {
        assertEquals("a (2).jpg.age", Names.numbered("a.jpg.age", 2))
        assertEquals("a (2).jpg.zip", Names.numbered("a.jpg.zip", 2))
        assertEquals("backup (2).zip", Names.numbered("backup.zip", 2))
    }

    /** Set LOCK_INTEROP to a directory to exchange files with other implementations. */
    @Test fun interop() {
        val dir = File(System.getenv("LOCK_INTEROP") ?: return)
        val plain = data(200_000)
        File(dir, "plain.bin").writeBytes(plain)
        File(dir, "ours.age").writeBytes(encrypt(Age.newKey(pw), plain))
        File(dir, "ours.zip").writeBytes(encrypt(ZipAes.newKey(pw, "a.jpg", 200_000), plain))
        File(dir, "ours64.zip").writeBytes(encrypt(ZipAes.newKey(pw, "a.jpg", 200_000, limit = 1000), plain))
        File(dir, "theirs.age").takeIf { it.exists() }?.let { assertArrayEquals(plain, decrypt(Lock.AGE, it.readBytes())) }
    }
}
