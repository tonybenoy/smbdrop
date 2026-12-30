package com.tonybenoy.smbdrop.data

import org.bouncycastle.crypto.digests.SHA1Digest
import org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator
import org.bouncycastle.crypto.params.KeyParameter
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * A single-file ZIP, stored and encrypted with WinZip AES-256 (AE-2). Opens in 7-Zip, WinRAR and Keka.
 * Sizes go in the header, so the whole output is fixed once the salt is chosen. ZIP64 above 4 GB.
 */
object ZipAes {
    private const val MAX32 = 0xFFFFFFFFL
    private const val SALT = 16
    private const val MAC = 10
    private const val OVERHEAD = SALT + 2 + MAC

    private class Keys(val aes: ByteArray, val mac: ByteArray, val check: ByteArray)

    private fun derive(password: String, salt: ByteArray): Keys {
        val g = PKCS5S2ParametersGenerator(SHA1Digest())
        g.init(password.toByteArray(), salt, 1000)     // the iteration count is fixed by the format
        val k = (g.generateDerivedParameters(66 * 8) as KeyParameter).key
        return Keys(k.copyOfRange(0, 32), k.copyOfRange(32, 64), k.copyOfRange(64, 66))
    }

    /** AES-CTR with the little-endian counter WinZip uses, which javax.crypto's CTR mode does not offer. */
    private class Ctr(key: ByteArray) {
        private val ecb = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }
        private val blocks = ByteArray(1 shl 16)
        private var stream = ByteArray(0)
        private var pos = 0
        private var counter = 1L

        fun apply(data: ByteArray, len: Int) {
            for (i in 0 until len) {
                if (pos == stream.size) {
                    for (b in 0 until blocks.size / 16) { val c = counter++; for (j in 0 until 8) blocks[b * 16 + j] = (c ushr (8 * j)).toByte() }
                    stream = ecb.doFinal(blocks); pos = 0
                }
                data[i] = (data[i].toInt() xor stream[pos++].toInt()).toByte()
            }
        }
    }

    private fun hmac(key: ByteArray) = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(key, "HmacSHA1")) }

    private class Le {
        private val o = ByteArrayOutputStream()
        fun u16(v: Int) = apply { o.write(v); o.write(v ushr 8) }
        fun u32(v: Long) = apply { for (i in 0 until 4) o.write((v ushr (8 * i)).toInt()) }
        fun u64(v: Long) = apply { for (i in 0 until 8) o.write((v ushr (8 * i)).toInt()) }
        fun raw(b: ByteArray) = apply { o.write(b) }
        fun done(): ByteArray = o.toByteArray()
    }

    class Key internal constructor(
        private val header: ByteArray, private val name: ByteArray, private val size: Long,
        private val keys: Any, private val limit: Long,
    ) : LockKey {
        private val packed = size + OVERHEAD
        private val big = packed >= limit

        /** The WinZip AES extra field, plus ZIP64 sizes when they don't fit in 32 bits. */
        private fun extra() = Le().apply {
            if (big) u16(1).u16(16).u64(size).u64(packed)
            u16(0x9901).u16(7).u16(2).u16(0x4541).raw(byteArrayOf(3, 0, 0))
        }.done()

        private fun Le.common() = u16(51).u16(0x800 or 1).u16(99).u16(0).u16(0x21).u32(0)
            .u32(if (big) MAX32 else packed).u32(if (big) MAX32 else size).u16(name.size).u16(extra().size)

        private fun directory(): ByteArray {
            val at = header.size - SALT - 2 + packed     // where the central directory starts
            val entry = Le().u32(0x02014b50).u16(51).apply { common() }.u16(0).u16(0).u16(0).u32(0).u32(0).raw(name).raw(extra()).done()
            val out = Le().raw(entry)
            val far = at >= limit
            if (far) {
                out.u32(0x06064b50).u64(44).u16(51).u16(51).u32(0).u32(0).u64(1).u64(1).u64(entry.size.toLong()).u64(at)
                out.u32(0x07064b50).u32(0).u64(at + entry.size).u32(1)
            }
            return out.u32(0x06054b50).u16(0).u16(0).u16(1).u16(1).u32(entry.size.toLong()).u32(if (far) MAX32 else at).u16(0).done()
        }

        internal fun localHeader(): ByteArray = Le().u32(0x04034b50).apply { common() }.raw(name).raw(extra()).done()

        override fun cipherSize(plain: Long) = header.size + plain + MAC + directory().size
        override fun fits(plain: Long) = plain == size

        override fun encrypting(src: InputStream): InputStream = object : BlockStream(header) {
            private val k = keys as Keys
            private val ctr = Ctr(k.aes)
            private val mac = hmac(k.mac)
            private val buf = ByteArray(1 shl 16)
            private var left = size
            private var finished = false

            override fun next(): ByteArray? {
                if (left > 0) {
                    val n = src.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                    if (n < 0) throw IOException("The file changed while it was being sent")
                    left -= n
                    ctr.apply(buf, n); mac.update(buf, 0, n)
                    return buf.copyOf(n)
                }
                if (finished) return null
                finished = true
                return mac.doFinal().copyOf(MAC) + directory()
            }

            override fun close() = src.close()
        }
    }

    /** [limit] is only lowered by tests, to exercise ZIP64 without a 4 GB file. */
    fun newKey(password: String, fileName: String, size: Long, limit: Long = MAX32): Key {
        require(password.isNotEmpty() && size >= 0)
        val salt = ByteArray(SALT).also(SecureRandom()::nextBytes)
        val keys = derive(password, salt)
        val name = fileName.toByteArray()
        val head = Key(ByteArray(0), name, size, keys, limit).localHeader()
        return Key(head + salt + keys.check, name, size, keys, limit)
    }

    private class Head(val bytes: ByteArray, val name: ByteArray, val size: Long, val big: Boolean)

    private fun InputStream.take(n: Int): ByteArray {
        val b = ByteArray(n)
        if (Age.fill(this, b, 0) != n) throw BadFile()
        return b
    }

    private fun ByteArray.le(at: Int, n: Int): Long {
        var v = 0L
        for (i in 0 until n) v = v or ((this[at + i].toLong() and 0xff) shl (8 * i))
        return v
    }

    /** Reads a local file header of the kind we write: AES-256 around stored data, sizes up front. */
    private fun header(src: InputStream): Head {
        val fixed = src.take(30)
        if (fixed.le(0, 4) != 0x04034b50L || fixed.le(8, 2) != 99L || fixed.le(6, 2) and 8 != 0L) throw BadFile()
        val name = src.take(fixed.le(26, 2).toInt()); val extra = src.take(fixed.le(28, 2).toInt())
        var size = fixed.le(22, 4); var aes = false; var big = false
        var at = 0
        while (at + 4 <= extra.size) {
            val id = extra.le(at, 2); val len = extra.le(at + 2, 2).toInt()
            if (at + 4 + len > extra.size) throw BadFile()
            if (id == 0x9901L && len == 7) aes = extra[at + 8] == 3.toByte() && extra.le(at + 9, 2) == 0L
            if (id == 1L && len >= 16 && size == MAX32) { size = extra.le(at + 4, 8); big = true }
            at += 4 + len
        }
        if (!aes || size < 0 || (size == MAX32 && !big)) throw BadFile()
        return Head(fixed + name + extra, name, size, big)
    }

    fun isOurs(src: InputStream) = try { header(src); true } catch (e: BadFile) { false }

    fun readKey(src: InputStream, password: String): Key {
        val h = header(src)
        val salt = src.take(SALT); val check = src.take(2)
        val keys = derive(password, salt)
        if (!MessageDigest.isEqual(check, keys.check)) throw BadPassword()
        return Key(h.bytes + salt + check, h.name, h.size, keys, if (h.big) h.size else MAX32)
    }

    /**
     * Plaintext of the entry. The authentication code is at the end, so tampering is only reported after the last block:
     * callers must throw away their output on an exception.
     */
    fun decrypting(src: InputStream, password: String): InputStream {
        val h = header(src)
        val salt = src.take(SALT); val check = src.take(2)
        val keys = derive(password, salt)
        if (!MessageDigest.isEqual(check, keys.check)) throw BadPassword()
        return object : BlockStream(ByteArray(0)) {
            private val ctr = Ctr(keys.aes)
            private val mac = hmac(keys.mac)
            private var left = h.size
            private var verified = false

            override fun next(): ByteArray? {
                if (left > 0) {
                    val b = ByteArray(minOf(left, 1L shl 16).toInt())
                    if (Age.fill(src, b, 0) != b.size) throw BadFile()
                    left -= b.size
                    mac.update(b); ctr.apply(b, b.size)
                    return b
                }
                if (!verified) {
                    if (!MessageDigest.isEqual(src.take(MAC), mac.doFinal().copyOf(MAC))) throw BadFile()
                    verified = true
                }
                return null
            }

            override fun close() = src.close()
        }
    }
}
