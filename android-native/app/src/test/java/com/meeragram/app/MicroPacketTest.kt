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
}
