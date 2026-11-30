package com.androidcameramcp.agent.transport

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Length-prefixed frame codec matching the server protocol.
 *
 * Frame = 4-byte big-endian length + payload
 * Payload = 1-byte kind (0x01 JSON, 0x02 JPEG) + content
 */
object MessageKind {
    const val JSON: Byte = 0x01
    const val JPEG: Byte = 0x02
}

const val MAX_FRAME_SIZE = 20 * 1024 * 1024

class FrameEncoder {
    fun encodeJson(jsonUtf8: ByteArray): ByteArray {
        require(jsonUtf8.size + 1 <= MAX_FRAME_SIZE) { "JSON frame too large" }
        val payloadLen = 1 + jsonUtf8.size
        val out = ByteBuffer.allocate(4 + payloadLen).order(ByteOrder.BIG_ENDIAN)
        out.putInt(payloadLen)
        out.put(MessageKind.JSON)
        out.put(jsonUtf8)
        return out.array()
    }

    fun encodeJpeg(jpeg: ByteArray): ByteArray {
        require(jpeg.size + 1 <= MAX_FRAME_SIZE) { "JPEG frame too large" }
        val payloadLen = 1 + jpeg.size
        val out = ByteBuffer.allocate(4 + payloadLen).order(ByteOrder.BIG_ENDIAN)
        out.putInt(payloadLen)
        out.put(MessageKind.JPEG)
        out.put(jpeg)
        return out.array()
    }
}

class FrameDecoder {
    private val buffer = ByteArrayOutputStream()
    private var expectedLength: Int? = null

    fun feed(data: ByteArray, offset: Int = 0, length: Int = data.size) {
        buffer.write(data, offset, length)
    }

    /**
     * @return Pair(kind, content) or null if a full frame is not ready.
     */
    fun decodeOne(): Pair<Byte, ByteArray>? {
        val bytes = buffer.toByteArray()
        if (bytes.size < 4) return null

        if (expectedLength == null) {
            val len = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.BIG_ENDIAN).int
            if (len <= 0 || len > MAX_FRAME_SIZE) {
                // discard header and reset
                reset()
                throw IllegalArgumentException("Invalid frame length: $len")
            }
            expectedLength = len
        }

        val total = 4 + expectedLength!!
        if (bytes.size < total) return null

        val kind = bytes[4]
        val content = bytes.copyOfRange(5, total)

        // keep remaining bytes
        val remaining = if (bytes.size > total) {
            bytes.copyOfRange(total, bytes.size)
        } else {
            ByteArray(0)
        }
        reset()
        if (remaining.isNotEmpty()) {
            buffer.write(remaining)
        }
        expectedLength = null
        return kind to content
    }

    fun reset() {
        buffer.reset()
        expectedLength = null
    }

    val buffered: Int get() = buffer.size()
}