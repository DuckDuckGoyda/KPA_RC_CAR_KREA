package com.rccar.controller

import com.rccar.controller.TestSupport.bytes
import com.rccar.controller.core.BadFrame
import com.rccar.controller.core.Crc8
import com.rccar.controller.core.Frame
import com.rccar.controller.core.FrameParser
import com.rccar.controller.core.Junk
import com.rccar.controller.core.PacketFormat
import com.rccar.controller.core.formatG
import com.rccar.controller.core.hexBytes
import com.rccar.controller.core.parsePythonInt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    private val fmt = PacketFormat()

    @Test
    fun crcCatalogueCheckValues() {
        assertEquals(0xA1, Crc8.PRESETS.getValue("CRC-8/MAXIM-DOW").check)
        assertEquals(0xA2, Crc8.PRESETS.getValue("CRC-8/0x31").check)
        assertEquals(0xF7, Crc8.PRESETS.getValue("CRC-8/NRSC-5").check)
        assertEquals(0xF4, Crc8.PRESETS.getValue("CRC-8/SMBUS").check)
        assertEquals("CRC-8/MAXIM-DOW", Crc8.DEFAULT.name)
    }

    @Test
    fun crcTableMatchesBitwiseMaxim() {
        val rng = java.util.Random(1)
        repeat(200) {
            val data = ByteArray(rng.nextInt(40)).also { rng.nextBytes(it) }
            var crc = 0
            for (b in data) {
                crc = crc xor (b.toInt() and 0xFF)
                repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x8C else crc ushr 1 }
            }
            assertEquals(crc, Crc8.DEFAULT.compute(data))
        }
    }

    @Test
    fun encodeMatchesWorkedExamples() {
        assertEquals("AC 53 04 00 01 04 AB", hexBytes(fmt.encode(0, bytes(0x04))))
        assertEquals("AC 53 06 00 01 03 32 EC 2F", hexBytes(fmt.encode(0, bytes(0x03, 50, -20))))
        assertEquals("AC 53 04 00 01 00 CA", hexBytes(fmt.encode(0, bytes(0x00))))
    }

    @Test
    fun parseRoundtripByteByByte() {
        val packet = fmt.encode(7, bytes(0, 1, 2, 3))
        val parser = FrameParser(fmt)
        val events = packet.flatMap { parser.feed(byteArrayOf(it)) }
        assertEquals(1, events.size)
        val frame = events[0] as Frame
        assertEquals(7, frame.sqn)
        assertEquals(1, frame.address)
        assertArrayEquals(bytes(0, 1, 2, 3), frame.payload)
        assertArrayEquals(packet, frame.raw)
    }

    @Test
    fun junkAroundFrames() {
        val parser = FrameParser(fmt)
        val data = "OK\r\n".toByteArray() + fmt.encode(1, bytes(4)) + "xyz".toByteArray() + fmt.encode(2, bytes(4))
        val events = parser.feed(data)
        assertEquals(listOf("Junk", "Frame", "Junk", "Frame"), events.map { it.javaClass.simpleName })
        assertArrayEquals("OK\r\n".toByteArray(), (events[0] as Junk).data)
        assertArrayEquals("xyz".toByteArray(), (events[2] as Junk).data)
    }

    @Test
    fun splitSyncWordIsKept() {
        val parser = FrameParser(fmt)
        val packet = fmt.encode(3, bytes(4))
        val first = parser.feed("hello".toByteArray() + packet.copyOfRange(0, 1))
        assertEquals(1, first.size)
        assertArrayEquals("hello".toByteArray(), (first[0] as Junk).data)
        val rest = parser.feed(packet.copyOfRange(1, packet.size))
        assertTrue(rest.single() is Frame)
    }

    @Test
    fun crcErrorThenResync() {
        val parser = FrameParser(fmt)
        val bad = fmt.encode(4, bytes(4)).also { it[it.size - 1] = (it.last().toInt() xor 0xFF).toByte() }
        val events = parser.feed(bad + fmt.encode(5, bytes(4)))
        assertTrue(events[0] is BadFrame && (events[0] as BadFrame).reason == "crc")
        val frames = events.filterIsInstance<Frame>()
        assertEquals(1, frames.size)
        assertEquals(5, frames[0].sqn)
    }

    @Test
    fun badLengthResyncs() {
        val parser = FrameParser(fmt)
        val events = parser.feed(bytes(0xAC, 0x53, 0xFF) + fmt.encode(9, bytes(4)))
        assertTrue(events[0] is BadFrame && (events[0] as BadFrame).reason == "length")
        assertTrue(events.any { it is Frame && it.sqn == 9 })
    }

    @Test
    fun stalePartialFrameIsDropped() {
        var now = 0.0
        val parser = FrameParser(fmt, frameTimeoutMs = 100.0, clockMs = { now })
        val packet = fmt.encode(1, bytes(4))
        assertTrue(parser.feed(packet.copyOfRange(0, 4)).isEmpty())
        now = 50.0
        assertTrue(parser.flushStale().isEmpty())
        now = 200.0
        val stale = parser.flushStale()
        assertTrue(stale.single() is BadFrame && (stale[0] as BadFrame).reason == "incomplete")
        assertTrue(parser.feed(packet)[0] is Frame)
    }

    @Test
    fun customSyncWord() {
        val custom = PacketFormat(sync = listOf(0x55))
        val events = FrameParser(custom).feed(custom.encode(0, bytes(1, 2)))
        assertTrue(events[0] is Frame)
    }

    @Test
    fun pythonGeneralFormat() {
        assertEquals("45", formatG(45.0, 4))
        assertEquals("-45", formatG(-45.0, 4))
        assertEquals("78.12", formatG(78.125, 4))
        assertEquals("0.0001", formatG(0.0001, 4))
        assertEquals("1e-05", formatG(0.00001, 4))
        assertEquals("1.234e+04", formatG(12345.0, 4))
        assertEquals("1e+20", formatG(1e20, 4))
        assertEquals("123.5", formatG(123.456, 4))
        assertEquals("1.5", formatG(1.5))
        assertEquals("80", formatG(80.0))
        assertEquals("0", formatG(0.0, 4))
    }

    @Test
    fun pythonIntParsing() {
        assertEquals(31L, parsePythonInt("0x1F")!!.toLong())
        assertEquals(5L, parsePythonInt("0b101")!!.toLong())
        assertEquals(-5L, parsePythonInt("-5")!!.toLong())
        assertEquals(7L, parsePythonInt("007")!!.toLong())
        assertNull(parsePythonInt("007", leadingZeros = false))
        assertEquals(1000L, parsePythonInt("1_000")!!.toLong())
        assertNull(parsePythonInt("fast"))
        assertNull(parsePythonInt("1__0"))
    }
}
