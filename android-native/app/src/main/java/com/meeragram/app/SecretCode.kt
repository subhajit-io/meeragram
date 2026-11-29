package com.meeragram.app

import javax.crypto.SecretKey

/**
 * Encodes/decodes compact E2EE messages as printable Base85 "MG1:..." secret codes
 * safe for single-septet GSM-7 SMS (160 chars) or copy-paste over any channel.
 */
object SecretCode {
    private const val PREFIX = "MG1:"
    // 85 single-septet GSM-7 printable ASCII characters
    private const val ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz!#$%&'()*+,-./:;<=>?@_\""
    init { require(ALPHABET.length == 85) }
    private val REV = IntArray(128) { -1 }.apply {
        for (i in ALPHABET.indices) this[ALPHABET[i].code] = i
    }

    fun encodeBase85(data: ByteArray): String {
        val sb = StringBuilder((data.size * 5 + 3) / 4)
        var i = 0
        while (i < data.size) {
            val rem = minOf(4, data.size - i)
            var v = 0L
            for (j in 0 until rem) {
                v = (v shl 8) or (data[i + j].toLong() and 0xFFL)
            }
            val outLen = rem + 1
            val chars = CharArray(outLen)
            for (k in outLen - 1 downTo 0) {
                chars[k] = ALPHABET[(v % 85L).toInt()]
                v /= 85L
            }
            sb.append(chars)
            i += rem
        }
        return sb.toString()
    }

    fun decodeBase85(str: String): ByteArray {
        val out = ArrayList<Byte>(str.length * 4 / 5)
        var i = 0
        while (i < str.length) {
            val chunkLen = minOf(5, str.length - i)
            require(chunkLen >= 2) { "Invalid Base85 tail" }
            var v = 0L
            for (j in 0 until chunkLen) {
                val ch = str[i + j].code
                val d = if (ch < 128) REV[ch] else -1
                require(d >= 0) { "Invalid Base85 char" }
                v = v * 85L + d
            }
            val byteCount = chunkLen - 1
            for (shift in (byteCount - 1) downTo 0) {
                out.add(((v shr (shift * 8)) and 0xFFL).toByte())
            }
            i += chunkLen
        }
        return out.toByteArray()
    }

    /**
     * Exact encoded MG1:... character count for a given message text.
     */
    fun estimateEncodedLength(text: String, senderIdLen: Int = 6): Int {
        val rawUtf8 = text.toByteArray(Charsets.UTF_8)
        val compressed = MicroPacket.compressText(text)
        val tLen = minOf(rawUtf8.size, compressed.size)
        // 28B AES-GCM (12B IV + 16B tag) + 1B flags + 1B senderLen + senderIdLen + tLen
        val cipherBytes = 28 + 2 + senderIdLen + tLen
        val full = cipherBytes / 4
        val rem = cipherBytes % 4
        val b85Len = full * 5 + if (rem > 0) rem + 1 else 0
        return PREFIX.length + b85Len
    }

    fun encodeMessage(sharedKey: SecretKey, roomId: String, senderId: String, text: String): String {
        val sBytes = senderId.toByteArray(Charsets.UTF_8)
        require(sBytes.size <= 255) { "Sender ID too long" }
        val rawUtf8 = text.toByteArray(Charsets.UTF_8)
        val compressed = MicroPacket.compressText(text)
        val isCompressed = compressed.size < rawUtf8.size
        val tBytes = if (isCompressed) compressed else rawUtf8

        val plain = ByteArray(2 + sBytes.size + tBytes.size)
        plain[0] = if (isCompressed) 1 else 0
        plain[1] = (sBytes.size and 0xFF).toByte()
        System.arraycopy(sBytes, 0, plain, 2, sBytes.size)
        System.arraycopy(tBytes, 0, plain, 2 + sBytes.size, tBytes.size)

        val cipher = CryptoHelper.encryptPayload(sharedKey, plain, roomId, "a")
        return PREFIX + encodeBase85(cipher)
    }

    data class DecodedSecret(val sender: String, val text: String)

    fun decodeMessage(sharedKey: SecretKey, roomId: String, code: String): DecodedSecret {
        val trimmed = code.trim()
        require(trimmed.startsWith(PREFIX)) { "Not a meeragram MG1 secret code" }
        val cipher = decodeBase85(trimmed.substring(PREFIX.length))
        val plain = CryptoHelper.decryptPayload(sharedKey, cipher, roomId, "a")
        require(plain.size >= 2) { "Corrupt secret payload" }
        val isCompressed = (plain[0].toInt() and 0x01) == 1
        val sLen = plain[1].toInt() and 0xFF
        require(plain.size >= 2 + sLen) { "Corrupt sender length" }
        val sender = plain.copyOfRange(2, 2 + sLen).toString(Charsets.UTF_8)
        val tSlice = plain.copyOfRange(2 + sLen, plain.size)
        val text = if (isCompressed) MicroPacket.decompressText(tSlice) else tSlice.toString(Charsets.UTF_8)
        return DecodedSecret(sender, text)
    }
}
