package com.tonybenoy.smbdrop.data

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.generators.SCrypt
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Password encryption in the age v1 format (https://age-encryption.org/v1), so files open on a PC with `age -d`.
 * The payload is independent 64 KiB chunks, which is what lets an interrupted upload resume.
 */
object Age {
    const val SUFFIX = ".age"
    const val CHUNK = 64 * 1024
    const val SEALED = CHUNK + 16
    private const val LOG_N = 16          // 64 MB of scrypt memory: fits a phone heap
    private const val MAX_LOG_N = 18      // what the age command line tool writes

    /** [header] is everything before the first chunk, including the payload nonce. */
    class Key(val header: ByteArray, internal val payload: ByteArray) : LockKey {
        override fun cipherSize(plain: Long) = header.size + plain + 16 * maxOf(1L, (plain + CHUNK - 1) / CHUNK)
        override fun fits(plain: Long) = true
        override fun encrypting(src: InputStream): InputStream =
            Chunked(src, CHUNK, header) { index, data, len, last -> aead(true, payload, nonce(index, last), data, len) }
    }

    private val random = SecureRandom()
    private fun bytes(n: Int) = ByteArray(n).also(random::nextBytes)
    private fun b64(b: ByteArray) = Base64.getEncoder().withoutPadding().encodeToString(b)

    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: String) = ByteArray(32).also {
        HKDFBytesGenerator(SHA256Digest()).apply { init(HKDFParameters(ikm, salt, info.toByteArray())) }.generateBytes(it, 0, 32)
    }

    private fun mac(fileKey: ByteArray, head: String) = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(hkdf(fileKey, ByteArray(0), "header"), "HmacSHA256")); doFinal(head.toByteArray())
    }

    @Synchronized   // one derivation at a time, parallel transfers would otherwise multiply the memory use
    private fun wrapKey(password: String, salt: ByteArray, logN: Int): ByteArray = try {
        SCrypt.generate(password.toByteArray(), "age-encryption.org/v1/scrypt".toByteArray() + salt, 1 shl logN, 8, 1, 32)
    } catch (e: OutOfMemoryError) { throw BadFile() }   // made elsewhere with more memory than this phone can give

    private fun aead(encrypt: Boolean, key: ByteArray, nonce: ByteArray, data: ByteArray, len: Int): ByteArray {
        val c = ChaCha20Poly1305()
        c.init(encrypt, AEADParameters(KeyParameter(key), 128, nonce))
        val out = ByteArray(c.getOutputSize(len))
        val n = c.processBytes(data, 0, len, out, 0)
        c.doFinal(out, n)
        return out
    }

    private fun nonce(index: Long, last: Boolean) = ByteArray(12).also {
        for (i in 0 until 8) it[10 - i] = (index ushr (8 * i)).toByte()
        it[11] = if (last) 1 else 0
    }

    fun newKey(password: String, logN: Int = LOG_N): Key {
        require(password.isNotEmpty())
        val fileKey = bytes(16); val salt = bytes(16); val payloadNonce = bytes(16)
        val body = aead(true, wrapKey(password, salt, logN), ByteArray(12), fileKey, 16)
        val head = "age-encryption.org/v1\n-> scrypt ${b64(salt)} $logN\n${b64(body)}\n---"
        val header = "$head ${b64(mac(fileKey, head))}\n".toByteArray() + payloadNonce
        return Key(header, hkdf(fileKey, payloadNonce, "payload"))
    }

    /** Consumes the header from [src] and leaves it at the first chunk. */
    fun readKey(src: InputStream, password: String): Key {
        val raw = ByteArrayOutputStream()
        fun line(): String {
            val s = StringBuilder()
            while (true) {
                val b = src.read()
                if (b < 0 || s.length > 200) throw BadFile()
                raw.write(b)
                if (b == '\n'.code) return s.toString()
                s.append(b.toChar())
            }
        }
        val version = line(); val stanza = line(); val body = line(); val end = line()
        val args = stanza.split(' ')
        val logN = args.getOrNull(3)?.toIntOrNull()
        if (version != "age-encryption.org/v1" || args.size != 4 || args[0] != "->" || args[1] != "scrypt" || logN == null ||
            logN !in 1..MAX_LOG_N || !end.startsWith("--- ")) throw BadFile()
        val salt: ByteArray; val wrapped: ByteArray; val tag: ByteArray
        try {
            val d = Base64.getDecoder()
            salt = d.decode(args[2]); wrapped = d.decode(body); tag = d.decode(end.substring(4))
        } catch (e: IllegalArgumentException) { throw BadFile() }
        if (salt.size != 16 || wrapped.size != 32) throw BadFile()
        val fileKey = try { aead(false, wrapKey(password, salt, logN), ByteArray(12), wrapped, 32) }
        catch (e: org.bouncycastle.crypto.InvalidCipherTextException) { throw BadPassword() }
        if (!MessageDigest.isEqual(tag, mac(fileKey, "$version\n$stanza\n$body\n---"))) throw BadFile()
        val payloadNonce = ByteArray(16)
        if (fill(src, payloadNonce, 0) != 16) throw BadFile()
        raw.write(payloadNonce)
        return Key(raw.toByteArray(), hkdf(fileKey, payloadNonce, "payload"))
    }

    /** Reads until [buf] is full or the stream ends; returns the number of bytes now in [buf]. */
    fun fill(src: InputStream, buf: ByteArray, from: Int): Int {
        var at = from
        while (at < buf.size) { val n = src.read(buf, at, buf.size - at); if (n < 0) break; at += n }
        return at
    }

    /** One output block per chunk. Reads one byte ahead to know which chunk is the last. */
    private class Chunked(private val src: InputStream, size: Int, first: ByteArray,
                          private val transform: (index: Long, data: ByteArray, len: Int, last: Boolean) -> ByteArray) : BlockStream(first) {
        private val buf = ByteArray(size + 1)
        private var held = 0
        private var index = 0L
        private var finished = false

        override fun next(): ByteArray? {
            if (finished) return null
            val have = fill(src, buf, held)
            val last = have < buf.size
            val len = if (last) have else buf.size - 1
            val out = transform(index++, buf, len, last)
            if (last) finished = true else { buf[0] = buf[len]; held = 1 }
            return out
        }

        override fun close() = src.close()
    }

    /** Plaintext of a whole encrypted file. Throws [BadPassword] / [BadFile], also when the file was cut short. */
    fun decrypting(src: InputStream, password: String): InputStream {
        val key = readKey(src, password)
        return Chunked(src, SEALED, ByteArray(0)) { index, data, len, last ->
            try { aead(false, key.payload, nonce(index, last), data, len) }
            catch (e: org.bouncycastle.crypto.InvalidCipherTextException) { throw BadFile() }
            catch (e: org.bouncycastle.crypto.DataLengthException) { throw BadFile() }
        }
    }
}
