package com.androidcameramcp.agent

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.androidcameramcp.agent.transport.FrameDecoder
import com.androidcameramcp.agent.transport.FrameEncoder
import com.androidcameramcp.agent.transport.MessageKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Basic instrumented tests that run on a device or emulator.
 *
 * Full camera / TCP integration tests need a live gateway and are left to
 * manual or CI device farms. These tests lock in framing behaviour that
 * both sides of the protocol depend on.
 */
@RunWith(AndroidJUnit4::class)
class FramingInstrumentedTest {

    private val encoder = FrameEncoder()

    @Test
    fun encodeDecodeJsonRoundTrip() {
        val payload = """{"type":"heartbeat","device_id":"android-test"}""".toByteArray(Charsets.UTF_8)
        val frame = encoder.encodeJson(payload)
        val decoder = FrameDecoder()
        decoder.feed(frame)
        val decoded = decoder.decodeOne()
        assertNotNull(decoded)
        assertEquals(MessageKind.JSON, decoded!!.first)
        assertArrayEquals(payload, decoded.second)
    }

    @Test
    fun encodeDecodeJpegRoundTrip() {
        // Minimal JPEG: SOI + EOI
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        val frame = encoder.encodeJpeg(jpeg)
        val decoder = FrameDecoder()
        decoder.feed(frame)
        val decoded = decoder.decodeOne()
        assertNotNull(decoded)
        assertEquals(MessageKind.JPEG, decoded!!.first)
        assertArrayEquals(jpeg, decoded.second)
    }

    @Test
    fun splitFramesAcrossFeeds() {
        val a = encoder.encodeJson("""{"a":1}""".toByteArray())
        val b = encoder.encodeJson("""{"b":2}""".toByteArray())
        val combined = a + b
        val decoder = FrameDecoder()
        var count = 0
        for (byte in combined) {
            decoder.feed(byteArrayOf(byte))
            while (decoder.decodeOne() != null) count++
        }
        assertEquals(2, count)
    }
}
