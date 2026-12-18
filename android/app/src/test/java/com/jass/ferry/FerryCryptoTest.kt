package com.jass.ferry

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import kotlin.random.Random

class FerryCryptoTest {
    private val key = ByteArray(32) { it.toByte() }

    private fun enc(plain: ByteArray, k: ByteArray = key, nonces: () -> ByteArray = FerryCrypto::randomNonce) =
        ByteArrayOutputStream().also { FerryCrypto.encrypt(k, ByteArrayInputStream(plain), it, nonces) }.toByteArray()
    private fun dec(ct: ByteArray, k: ByteArray = key) = ByteArrayOutputStream().also { FerryCrypto.decrypt(k, ByteArrayInputStream(ct), it) }.toByteArray()

    @Test fun roundTripsVariousSizes() {
        for (size in listOf(0, 1, FerryCrypto.CHUNK - 1, FerryCrypto.CHUNK, FerryCrypto.CHUNK + 1, 3 * FerryCrypto.CHUNK + 999)) {
            val plain = Random(size).nextBytes(size)
            val ct = enc(plain)
            assertEquals("size formula for $size", FerryCrypto.encryptedSize(size.toLong()), ct.size.toLong())
            assertArrayEquals(plain, dec(ct))
        }
    }

    @Test fun rejectsWrongKeyTamperingAndTruncation() {
        val ct = enc(Random(1).nextBytes(2 * FerryCrypto.CHUNK + 5))
        assertThrows(Exception::class.java) { dec(ct, ByteArray(32) { 9 }) }
        val tampered = ct.copyOf().also { it[200] = (it[200].toInt() xor 1).toByte() }
        assertThrows(Exception::class.java) { dec(tampered) }
        val firstChunkEnd = 4 + 16 + FerryCrypto.CHUNK + 16
        assertThrows(Exception::class.java) { dec(ct.copyOf(firstChunkEnd)) }
    }

    @Test fun metaRoundTrip() {
        val sealed = FerryCrypto.sealMeta(key, """{"kind":"file","name":"ü.jpg"}""")
        assertEquals("""{"kind":"file","name":"ü.jpg"}""", FerryCrypto.openMeta(key, sealed))
    }

    /** The same fixed vector the Windows app's tests produce (docs/test-vectors.json): guarantees the two apps interoperate. */
    @Test fun matchesSharedVectorFromDesktop() {
        val file = listOf(File("../../docs/test-vectors.json"), File("../docs/test-vectors.json"), File("docs/test-vectors.json")).first { it.exists() }
        val v = JSONObject(file.readText())
        val k = Base64.getDecoder().decode(v.getString("key"))
        val encrypted = Base64.getDecoder().decode(v.getString("encrypted"))

        val plain = dec(encrypted, k)
        assertEquals(v.getInt("plainLength"), plain.size)
        assertEquals(v.getString("plainSha256"), MessageDigest.getInstance("SHA-256").digest(plain).joinToString("") { "%02x".format(it) })
        assertEquals(v.getString("metaJson"), FerryCrypto.openMeta(k, v.getString("meta")))

        // Encrypting with the same deterministic nonces must reproduce the desktop's bytes exactly.
        var n = 0
        val again = enc(plain, k) { ByteBuffer.allocate(12).putInt(8, ++n).array() }
        assertArrayEquals(encrypted, again)
        assertEquals(v.getString("meta"), FerryCrypto.sealMeta(k, v.getString("metaJson"), ByteArray(12) { 9 }))
    }
}
