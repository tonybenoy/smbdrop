package com.tonybenoy.smbdrop.data

import java.io.ByteArrayInputStream
import java.io.InputStream

class BadPassword : Exception("Wrong encryption password")
class BadFile : Exception("Not a readable encrypted file")

/** The key of one encrypted file. The same key and input always give the same bytes, which is what resume relies on. */
interface LockKey {
    fun cipherSize(plain: Long): Long
    /** False if this key's header was written for a source of another size. */
    fun fits(plain: Long): Boolean
    fun encrypting(src: InputStream): InputStream
}

/** A stream made of blocks produced on demand. */
abstract class BlockStream(private var out: ByteArray) : InputStream() {
    private var pos = 0
    protected abstract fun next(): ByteArray?

    private fun ready(): Boolean {
        while (pos == out.size) { out = next() ?: return false; pos = 0 }
        return true
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!ready()) return -1
        val n = minOf(len, out.size - pos)
        System.arraycopy(out, pos, b, off, n); pos += n
        return n
    }

    override fun read(): Int = if (ready()) out[pos++].toInt() and 0xff else -1
}

/** The two password formats: age (strong) and AES-256 ZIP (opens with more tools). */
object Lock {
    const val AGE = "age"
    const val ZIP = "zip"
    /** Enough of a file to hold either header, including a long ZIP entry name. */
    const val HEADER_MAX = 4096

    fun suffix(format: String) = ".$format"
    fun formatOfName(name: String) = listOf(AGE, ZIP).firstOrNull { name.endsWith(suffix(it)) }
    fun plainName(name: String) = formatOfName(name)?.let { name.removeSuffix(suffix(it)) } ?: name

    fun newKey(format: String, password: String, plainName: String, plainSize: Long): LockKey =
        if (format == ZIP) ZipAes.newKey(password, plainName, plainSize) else Age.newKey(password)

    fun readKey(format: String, src: InputStream, password: String): LockKey =
        if (format == ZIP) ZipAes.readKey(src, password) else Age.readKey(src, password)

    fun decrypting(format: String, src: InputStream, password: String): InputStream =
        if (format == ZIP) ZipAes.decrypting(src, password) else Age.decrypting(src, password)

    /** The format of a file we can decrypt, judged by its first bytes; null for anything else (an ordinary zip, say). */
    fun detect(head: ByteArray): String? = when {
        String(head.copyOf(minOf(head.size, 32)), Charsets.ISO_8859_1).startsWith("age-encryption.org/v1\n-> scrypt ") -> AGE
        ZipAes.isOurs(ByteArrayInputStream(head)) -> ZIP
        else -> null
    }

    fun opens(format: String, head: ByteArray, password: String): Boolean =
        try { readKey(format, ByteArrayInputStream(head), password); true }
        catch (e: BadPassword) { false } catch (e: BadFile) { false }
}
