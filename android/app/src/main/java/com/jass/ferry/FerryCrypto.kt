package com.jass.ferry

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Ferry v1 encryption (docs/PROTOCOL.md). Byte-compatible with desktop/src/core/crypto.ts;
 * verified in unit tests against docs/test-vectors.json.
 */
object FerryCrypto {
    val MAGIC = "FRY1".toByteArray()
    const val CHUNK = 1024 * 1024
    private val META_AAD = "ferry-meta-v1".toByteArray()
    private val random = SecureRandom()

    fun randomNonce(): ByteArray = ByteArray(12).also { random.nextBytes(it) }
    fun newKey(): ByteArray = ByteArray(32).also { random.nextBytes(it) }

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce)); updateAAD(aad) }

    private fun chunkAad(index: Long, final: Boolean): ByteArray =
        ByteBuffer.allocate(9).putLong(index).put(if (final) 1 else 0).array()

    fun sealMeta(key: ByteArray, json: String, nonce: ByteArray = randomNonce()): String {
        val ct = cipher(Cipher.ENCRYPT_MODE, key, nonce, META_AAD).doFinal(json.toByteArray(Charsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(nonce + ct)
    }

    fun openMeta(key: ByteArray, sealed: String): String {
        val raw = Base64.getUrlDecoder().decode(sealed)
        require(raw.size >= 28) { "Bad metadata" }
        return String(cipher(Cipher.DECRYPT_MODE, key, raw.copyOfRange(0, 12), META_AAD).doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
    }

    fun encryptedSize(plain: Long): Long {
        val chunks = if (plain == 0L) 1 else (plain + CHUNK - 1) / CHUNK
        return 4 + plain + chunks * (4 + 12 + 16)
    }

    /** Streams plaintext from [input] to [out] as a FRY1 stream. Reads one chunk ahead to flag the final one. */
    fun encrypt(key: ByteArray, input: InputStream, out: OutputStream, nonces: () -> ByteArray = ::randomNonce, onPlainBytes: (Long) -> Unit = {}) {
        out.write(MAGIC)
        var current = readChunk(input)
        var index = 0L
        var total = 0L
        while (true) {
            val next = if (current.size == CHUNK) readChunk(input) else ByteArray(0)
            val final = next.isEmpty()
            val nonce = nonces()
            val ct = cipher(Cipher.ENCRYPT_MODE, key, nonce, chunkAad(index++, final)).doFinal(current)
            out.write(ByteBuffer.allocate(4).putInt(ct.size).array()); out.write(nonce); out.write(ct)
            total += current.size; onPlainBytes(total)
            if (final) break
            current = next
        }
        out.flush()
    }

    private fun readChunk(input: InputStream): ByteArray {
        val buf = ByteArray(CHUNK); var n = 0
        while (n < CHUNK) { val r = input.read(buf, n, CHUNK - n); if (r < 0) break; n += r }
        return if (n == CHUNK) buf else buf.copyOf(n)
    }

    class CorruptStreamException(msg: String) : Exception(msg)

    /** Streams a FRY1 stream from [input] to plaintext in [out]. Rejects wrong keys, tampering, reordering and truncation. */
    fun decrypt(key: ByteArray, input: InputStream, out: OutputStream, onCipherBytes: (Long) -> Unit = {}) {
        val magic = readExactly(input, 4) ?: throw CorruptStreamException("Empty transfer")
        if (!magic.contentEquals(MAGIC)) throw CorruptStreamException("Not a Ferry v1 transfer")
        var index = 0L; var read = 4L
        while (true) {
            val header = readExactly(input, 16) ?: throw CorruptStreamException("Transfer is incomplete or truncated")
            val len = ByteBuffer.wrap(header, 0, 4).int
            if (len < 16 || len > CHUNK + 16) throw CorruptStreamException("Corrupt chunk")
            val nonce = header.copyOfRange(4, 16)
            val ct = readExactly(input, len) ?: throw CorruptStreamException("Transfer is incomplete or truncated")
            read += 16 + len; onCipherBytes(read)
            var final = false
            val plain = tryOpen(key, nonce, ct, index, false) ?: tryOpen(key, nonce, ct, index, true)?.also { final = true }
                ?: throw CorruptStreamException("Decryption failed — wrong key or damaged data")
            out.write(plain); index++
            if (final) {
                if (input.read() != -1) throw CorruptStreamException("Data after final chunk")
                break
            }
        }
        out.flush()
    }

    private fun tryOpen(key: ByteArray, nonce: ByteArray, ct: ByteArray, index: Long, final: Boolean): ByteArray? =
        try { cipher(Cipher.DECRYPT_MODE, key, nonce, chunkAad(index, final)).doFinal(ct) } catch (e: AEADBadTagException) { null }

    private fun readExactly(input: InputStream, n: Int): ByteArray? {
        val buf = ByteArray(n); var got = 0
        while (got < n) { val r = input.read(buf, got, n - got); if (r < 0) return if (got == 0) null else throw EOFException("Truncated"); got += r }
        return buf
    }
}
