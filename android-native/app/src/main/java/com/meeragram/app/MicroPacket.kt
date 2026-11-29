package com.meeragram.app

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Deflater
import java.util.zip.Inflater

object MicroPacket {
    const val VERSION = 2
    const val LEGACY_VERSION = 1
    const val FLAG_COMPRESSED = 0x01
    const val FLAG_ENCRYPTED = 0x02
    private const val ESCAPE_BYTE = 0xFE
    const val MAX_FRAME_BYTES = 4096

    // Exact 126-token dictionary (0x80..0xFD) matching protocol/microPacket.mjs
    private val DICTIONARY = arrayOf(
        "question", "explain", "formula", "please", "network", "problem", "answer", "teacher",
        "student", "chapter", "example", "homework", "village", "signal", "message", "offline",
        "because", "between", "through", "another", "before", "should", "could", "would",
        "number", "divide", "multiply", "subtract", "equation", "percent", "interest", "amount",
        "samajh", "nahi", "kaise", "kya", "hai", "hain", "bhai", "didi", "sir ", "madam ",
        "batao", "bataiye", "karo", "karen", "hota", "hoti", "iske", "iska", "baad", "pehle",
        "the ", "and ", "for ", "that ", "this ", "with ", "from ", "have ", "what ", "when ",
        "where ", "which ", "how ", "why ", "can ", "will ", "you ", "your ", "are ", "was ",
        "not ", "but ", "all ", "one ", "two ", "use ", "get ", "let ", "see ", "now ",
        "ing ", "tion", "ment", "ness", "able", "ight", "ough", "ther", "here", "wher",
        "http", "www.", ".com", "?", "!", "\n", "  ", ": ", ", ", ". ",
        "hello", "thanks", "okay", "good", "morning", "night", "today", "tomorrow",
        "time", "call", "send", "coming", "reached", "sorry", "haha", "nice",
        "sure", "wait", "done", "home", "work", "meeting", "check", "update"
    )

    private const val V1_DICT_LEN = 102
    private val TOKEN_TO_CODE = DICTIONARY.mapIndexed { idx, tok -> tok to (0x80 + idx) }.toMap()
    private val SORTED_TOKENS = DICTIONARY.sortedByDescending { it.length }
    private val V1_SORTED_TOKENS = DICTIONARY.take(V1_DICT_LEN).sortedByDescending { it.length }

    data class Frame(
        val roomHash: Int,
        val seqId: Int,
        val clientMsgId: Long,
        val sender: String,
        val encrypted: Boolean,
        val isCompressed: Boolean,
        val ciphertext: ByteArray?,
        val text: String?,
        val wireBytes: Int
    )

    data class SyncResponse(
        val latestSeq: Int,
        val frames: List<Frame>
    )

    fun hashRoomId(roomId: String): Int {
        var h = 0x811c9dc5.toInt()
        for (i in roomId.indices) {
            h = h xor roomId[i].code
            h *= 0x01000193
        }
        return h and 0xFFFFFF
    }

    fun compressText(text: String, maxTokens: Int = DICTIONARY.size): ByteArray {
        val tokens = if (maxTokens <= V1_DICT_LEN) V1_SORTED_TOKENS else SORTED_TOKENS
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < text.length) {
            var matched = false
            for (tok in tokens) {
                if (text.startsWith(tok, i)) {
                    out.write(TOKEN_TO_CODE.getValue(tok))
                    i += tok.length
                    matched = true
                    break
                }
            }
            if (!matched) {
                val cp = text.codePointAt(i)
                val charCount = Character.charCount(cp)
                val utf8 = text.substring(i, i + charCount).toByteArray(Charsets.UTF_8)
                for (b in utf8) {
                    val ub = b.toInt() and 0xFF
                    if (ub >= 0x80) {
                        out.write(ESCAPE_BYTE)
                    }
                    out.write(ub)
                }
                i += charCount
            }
        }
        return out.toByteArray()
    }

    fun decompressText(bytes: ByteArray): String {
        val raw = ByteArrayOutputStream()
        var i = 0
        while (i < bytes.size) {
            val b = bytes[i].toInt() and 0xFF
            if (b == ESCAPE_BYTE && i + 1 < bytes.size) {
                raw.write(bytes[++i].toInt() and 0xFF)
            } else if (b >= 0x80 && b - 0x80 < DICTIONARY.size) {
                raw.write(DICTIONARY[b - 0x80].toByteArray(Charsets.UTF_8))
            } else {
                raw.write(b)
            }
            i++
        }
        return raw.toByteArray().toString(Charsets.UTF_8)
    }

    fun encodeFrame(
        roomId: String,
        seqId: Int = 0,
        clientMsgId: Long = 0L,
        sender: String = "Guest",
        text: String = "",
        encrypted: Boolean = false,
        isCompressed: Boolean = false,
        ciphertext: ByteArray? = null,
        version: Int = VERSION
    ): ByteArray {
        val frameVersion = if (version == LEGACY_VERSION) LEGACY_VERSION else VERSION
        val roomHash = hashRoomId(roomId)
        val senderBytes = sender.take(24).toByteArray(Charsets.UTF_8)

        val useCompressed: Boolean
        val textBytes: ByteArray
        if (encrypted && ciphertext != null) {
            useCompressed = isCompressed
            textBytes = ciphertext
        } else {
            val rawUtf8 = text.toByteArray(Charsets.UTF_8)
            val compressed = compressText(text, if (frameVersion == LEGACY_VERSION) V1_DICT_LEN else DICTIONARY.size)
            useCompressed = compressed.size < rawUtf8.size
            textBytes = if (useCompressed) compressed else rawUtf8
        }

        val payloadLen = 1 + senderBytes.size + 4 + textBytes.size
        require(8 + payloadLen <= MAX_FRAME_BYTES) { "Frame exceeds $MAX_FRAME_BYTES byte limit" }

        val buf = ByteBuffer.allocate(8 + payloadLen).order(ByteOrder.BIG_ENDIAN)
        val flags = (if (useCompressed) FLAG_COMPRESSED else 0) or (if (encrypted) FLAG_ENCRYPTED else 0)
        buf.put(((frameVersion shl 4) or flags).toByte())
        buf.put(((roomHash shr 16) and 0xFF).toByte())
        buf.put(((roomHash shr 8) and 0xFF).toByte())
        buf.put((roomHash and 0xFF).toByte())
        buf.putShort((seqId and 0xFFFF).toShort())
        buf.putShort((payloadLen and 0xFFFF).toShort())

        buf.put((senderBytes.size and 0xFF).toByte())
        buf.put(senderBytes)
        buf.putInt(clientMsgId.toInt())
        buf.put(textBytes)
        return buf.array()
    }

    fun decodeFrame(bytes: ByteArray): Frame {
        require(bytes.size >= 13) { "Frame too short" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val b0 = buf.get().toInt() and 0xFF
        val version = b0 shr 4
        require(version == VERSION || version == LEGACY_VERSION) { "Unsupported version: $version" }

        val isCompressed = (b0 and FLAG_COMPRESSED) != 0
        val isEncrypted = (b0 and FLAG_ENCRYPTED) != 0
        val r1 = buf.get().toInt() and 0xFF
        val r2 = buf.get().toInt() and 0xFF
        val r3 = buf.get().toInt() and 0xFF
        val roomHash = (r1 shl 16) or (r2 shl 8) or r3
        val seqId = buf.short.toInt() and 0xFFFF
        val payloadLen = buf.short.toInt() and 0xFFFF

        val senderLen = buf.get().toInt() and 0xFF
        val senderBytes = ByteArray(senderLen)
        buf.get(senderBytes)
        val sender = senderBytes.toString(Charsets.UTF_8)
        val clientMsgId = buf.int.toLong() and 0xFFFFFFFFL

        val remaining = (8 + payloadLen) - buf.position()
        val textSlice = ByteArray(remaining)
        buf.get(textSlice)

        return if (isEncrypted) {
            Frame(roomHash, seqId, clientMsgId, sender, true, isCompressed, textSlice, null, 8 + payloadLen)
        } else {
            val text = if (isCompressed) decompressText(textSlice) else textSlice.toString(Charsets.UTF_8)
            Frame(roomHash, seqId, clientMsgId, sender, false, isCompressed, null, text, 8 + payloadLen)
        }
    }

    fun encodeSyncRequest(roomId: String, lastSeenSeq: Int, frames: List<ByteArray>): ByteArray {
        val roomHash = hashRoomId(roomId)
        val total = 6 + frames.sumOf { 2 + it.size }
        val buf = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
        buf.put(((roomHash shr 16) and 0xFF).toByte())
        buf.put(((roomHash shr 8) and 0xFF).toByte())
        buf.put((roomHash and 0xFF).toByte())
        buf.putShort((lastSeenSeq and 0xFFFF).toShort())
        buf.put((frames.size and 0xFF).toByte())
        for (f in frames) {
            buf.putShort((f.size and 0xFFFF).toShort())
            buf.put(f)
        }
        return buf.array()
    }

    fun decodeSyncResponse(bytes: ByteArray): SyncResponse {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val latestSeq = buf.short.toInt() and 0xFFFF
        val count = buf.get().toInt() and 0xFF
        val frames = ArrayList<Frame>(count)
        for (i in 0 until count) {
            val len = buf.short.toInt() and 0xFFFF
            val slice = ByteArray(len)
            buf.get(slice)
            frames.add(decodeFrame(slice))
        }
        return SyncResponse(latestSeq, frames)
    }

    /**
     * Super-Low mode binary compression: runs dictionary compression, then raw DEFLATE,
     * picking whichever is smallest (0xFF prefix marks DEFLATE-wrapped payload).
     */
    fun compressMax(text: String): Pair<Boolean, ByteArray> {
        val raw = text.toByteArray(Charsets.UTF_8)
        val dict = compressText(text)
        val bestBase = if (dict.size < raw.size) dict else raw
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        val deflated = try {
            deflater.setInput(raw)
            deflater.finish()
            val out = ByteArrayOutputStream(raw.size)
            out.write(0xFF)
            val buf = ByteArray(256)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
        val smallest = listOf(raw, dict, deflated).minByOrNull { it.size }!!
        return Pair(smallest !== raw, smallest)
    }

    fun decompressSmart(bytes: ByteArray): String {
        if (bytes.isNotEmpty() && (bytes[0].toInt() and 0xFF) == 0xFF) {
            val inflater = Inflater(true)
            return try {
                inflater.setInput(bytes, 1, bytes.size - 1)
                val out = ByteArrayOutputStream(bytes.size * 2)
                val buf = ByteArray(256)
                while (!inflater.finished()) {
                    val n = inflater.inflate(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.toString(Charsets.UTF_8.name())
            } finally {
                inflater.end()
            }
        }
        return decompressText(bytes)
    }
}
