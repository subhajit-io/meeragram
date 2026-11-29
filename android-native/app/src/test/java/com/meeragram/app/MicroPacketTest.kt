package com.meeragram.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MicroPacketTest {
    @Test
    fun roundTripBilingualAndE2ee() {
        val roomId = "dm:alice:bob"
        val sender = "a"
        val text = "hello good morning bhai network nahi hai 🙏"
        val compressed = MicroPacket.compressText(text)
        assertEquals(text, MicroPacket.decompressText(compressed))

        val key = CryptoHelper.deriveWrapKey("test-pin-1234", ByteArray(16) { 1 })
        val cipher = CryptoHelper.encryptPayload(key, compressed, roomId, sender)
        val frame = MicroPacket.encodeFrame(
            roomId = roomId,
            seqId = 1,
            clientMsgId = 42L,
            sender = sender,
            encrypted = true,
            isCompressed = true,
            ciphertext = cipher
        )
        val decoded = MicroPacket.decodeFrame(frame)
        assertTrue(decoded.encrypted)
        val plain = CryptoHelper.decryptPayload(key, decoded.ciphertext!!, roomId, decoded.sender)
        assertEquals(text, MicroPacket.decompressText(plain))
    }

    @Test
    fun secretCodeRoundTripAndExactEstimate() {
        val roomId = "dm:alice:bob"
        val key = CryptoHelper.deriveWrapKey("test-pin-1234", ByteArray(16) { 2 })
        for (len in 0..17) {
            val raw = ByteArray(len) { (it * 37 + 5).toByte() }
            val b85 = SecretCode.encodeBase85(raw)
            org.junit.Assert.assertArrayEquals(raw, SecretCode.decodeBase85(b85))
        }
        val msg = "Reached home safely bhai"
        val code = SecretCode.encodeMessage(key, roomId, "abc123", msg)
        assertTrue(code.startsWith("MG1:"))
        assertEquals(SecretCode.estimateEncodedLength(msg, 6), code.length)
        assertTrue(code.length <= 160)
        val out = SecretCode.decodeMessage(key, roomId, code)
        assertEquals("abc123", out.sender)
        assertEquals(msg, out.text)
    }

    @Test
    fun superLowDeflateCompressionRoundTrip() {
        val longText = "network problem hai bhai please explain the formula again ".repeat(6)
        val (isComp, packed) = MicroPacket.compressMax(longText)
        assertTrue(isComp)
        assertTrue(packed.size < longText.toByteArray(Charsets.UTF_8).size / 2)
        assertEquals(longText, MicroPacket.decompressSmart(packed))
    }
}
