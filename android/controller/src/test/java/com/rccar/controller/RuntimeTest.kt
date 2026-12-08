package com.rccar.controller

import com.rccar.controller.TestSupport.bytes
import com.rccar.controller.core.Frame
import com.rccar.controller.core.FrameParser
import com.rccar.controller.core.LinkSettings
import com.rccar.controller.core.Profile
import com.rccar.controller.core.flatten
import com.rccar.controller.core.parseMacro
import com.rccar.controller.runtime.DriveController
import com.rccar.controller.runtime.EchoStats
import com.rccar.controller.runtime.EchoTester
import com.rccar.controller.runtime.LinkManager
import com.rccar.controller.runtime.LinkState
import com.rccar.controller.runtime.LogEntry
import com.rccar.controller.runtime.LoopbackTransport
import com.rccar.controller.runtime.MacroRunner
import com.rccar.controller.runtime.NotConnectedException
import com.rccar.controller.runtime.PortInfo
import com.rccar.controller.runtime.ReplyEvent
import com.rccar.controller.runtime.RoutingTransport
import com.rccar.controller.runtime.Transport
import com.rccar.controller.runtime.VirtualScheduler
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Link / drive / macro / echo behaviour, driven through a fake transport and the loopback, on virtual time. */
class RuntimeTest {
    class FakeTransport : Transport() {
        var open = false
        val written = mutableListOf<ByteArray>()
        override val isOpen get() = open
        override val isConnecting get() = false
        override val port: PortInfo? get() = if (open) PortInfo("FAKE") else null

        fun openNow() {
            open = true
            opened.emit(PortInfo("FAKE"))
        }

        override fun open(port: PortInfo) = openNow()
        override fun cancelOpen() {}

        override fun close(reason: String) {
            open = false
            closed.emit(reason)
        }

        override fun write(data: ByteArray): Boolean {
            written.add(data.copyOf())
            dataSent.emit(data)
            return true
        }
    }

    private val sched = VirtualScheduler()

    private fun fast(base: Profile, change: (LinkSettings) -> LinkSettings = { it }): Profile {
        val link = base.link.copy(replyTimeoutMs = 30, retryIntervalMs = 40, retries = 2, lostAfterFailures = 3)
        return base.copy(link = change(link))
    }

    private class Setup(val profile: Profile, val transport: FakeTransport, val link: LinkManager, val entries: MutableList<LogEntry>)

    private fun setup(change: (LinkSettings) -> LinkSettings = { it }): Setup {
        val profile = fast(TestSupport.profile, change)
        val transport = FakeTransport()
        val link = LinkManager(transport, profile, sched)
        val entries = mutableListOf<LogEntry>()
        link.logEntry.connect { entries.add(it) }
        transport.openNow()
        return Setup(profile, transport, link, entries)
    }

    private fun decode(profile: Profile, data: ByteArray): Frame = FrameParser(profile.packet).feed(data).single() as Frame

    private fun reply(profile: Profile, sqn: Int, ack: Int = 0, data: ByteArray = ByteArray(0)) =
        profile.packet.encode(sqn, byteArrayOf(ack.toByte()) + data)

    private fun waitUntil(timeoutMs: Double = 2000.0, condition: () -> Boolean) =
        assertTrue("condition not reached", sched.advanceUntil(timeoutMs, condition = condition))

    @Test
    fun commandReplyRoundtrip() {
        val s = setup()
        s.link.sendCommand("SS_SA 10 -5")
        waitUntil { s.transport.written.size == 1 }
        val frame = decode(s.profile, s.transport.written[0])
        assertEquals(0, frame.sqn)
        assertArrayEquals(bytes(0x03, 10, 0xFB), frame.payload)

        sched.advance(5.0)
        s.transport.dataReceived.emit(reply(s.profile, 0))
        assertEquals(LinkState.OK, s.link.state)
        val rx = s.entries.last { it.direction == "rx" }
        assertEquals("команда принята", rx.status)
        assertEquals(5.0, rx.rttMs!!, 1.0)
    }

    @Test
    fun timeoutRetriesWithNewSqnThenLinkLost() {
        val s = setup()
        s.link.sendCommand("LED 0")
        waitUntil { s.transport.written.size == 3 }
        assertEquals(listOf(0, 1, 2), s.transport.written.map { decode(s.profile, it).sqn })
        waitUntil { s.link.state == LinkState.LOST }
        assertEquals(3, s.link.stats.timeouts)
    }

    @Test
    fun decodedReplyIsPublished() {
        val s = setup()
        val replies = mutableListOf<ReplyEvent>()
        s.link.replyReceived.connect { replies.add(it) }
        s.link.sendCommand("GET_TEL")
        waitUntil { s.transport.written.size == 1 }
        s.transport.dataReceived.emit(s.transport.written[0]) // an echo is not a reply
        assertTrue(replies.isEmpty())

        s.link.sendCommand("GET_TEL")
        waitUntil { s.transport.written.size == 2 }
        val telemetry = bytes(7, 0x10, 0x00) + ByteArray(10) + bytes(200, 0xFE)
        s.transport.dataReceived.emit(reply(s.profile, 1, data = telemetry))
        assertEquals(1, replies.size)
        assertFalse(replies[0].late)
        assertEquals("GET_TEL", replies[0].command.name)
        assertEquals("7", replies[0].info.fields.toMap()["TLM_NUM"])
    }

    @Test
    fun lateReplyIsRecognised() {
        val s = setup { it.copy(retries = 0) }
        s.link.sendCommand("GET_TEL")
        waitUntil { s.link.stats.timeouts == 1 }
        s.transport.dataReceived.emit(reply(s.profile, 0))
        assertEquals("опоздал", s.entries.last().status)
    }

    @Test
    fun driveCommandsCoalesce() {
        val s = setup()
        s.link.sendCommand("GET_TEL") // in flight
        waitUntil { s.transport.written.size == 1 }
        for (speed in listOf(10, 20, 30)) s.link.sendCommand("SS_SA $speed 0", "drive", coalesce = "drive0", retries = 0)
        s.transport.dataReceived.emit(reply(s.profile, 0))
        waitUntil { s.transport.written.size == 2 }
        assertArrayEquals(bytes(0x03, 30, 0), decode(s.profile, s.transport.written[1]).payload)
    }

    @Test
    fun echoedPacketCountsAsAlive() {
        val s = setup()
        s.link.sendCommand("GET_TEL")
        waitUntil { s.transport.written.size == 1 }
        s.transport.dataReceived.emit(s.transport.written[0])
        assertEquals(LinkState.OK, s.link.state)
        assertEquals("эхо", s.entries.last().status)
    }

    @Test
    fun emergencyStopJumpsTheQueue() {
        val s = setup()
        s.link.sendCommand("GET_TEL")
        waitUntil { s.transport.written.size == 1 }
        s.link.sendCommand("LED 0")
        s.link.emergencyStop()
        s.transport.dataReceived.emit(reply(s.profile, 0))
        waitUntil { s.transport.written.size == 2 }
        assertArrayEquals(bytes(0x03, 0, 0), decode(s.profile, s.transport.written[1]).payload)
        s.transport.dataReceived.emit(reply(s.profile, 1))
        sched.advance(50.0)
        assertEquals(2, s.transport.written.size) // LED 0 was dropped
    }

    @Test
    fun stopNowBypassesTheReplyWaitAndSurvivesClose() {
        val s = setup()
        s.link.sendCommand("GET_TEL")
        waitUntil { s.transport.written.size == 1 } // now awaiting its reply
        s.link.emergencyStop() // queued behind the request in flight
        s.link.sendStopNow()
        assertEquals(2, s.transport.written.size) // written at once, without waiting
        val stop = decode(s.profile, s.transport.written[1])
        assertArrayEquals(bytes(0x03, 0, 0), stop.payload)
        assertEquals(1, stop.sqn) // takes the next SQN like any packet
        s.transport.close("")
        sched.advance(500.0)
        assertEquals(2, s.transport.written.size) // the queued stop died with the connection
    }

    @Test
    fun stopNowReplyIsRecognised() {
        val s = setup()
        s.link.sendStopNow()
        sched.advance(4.0)
        s.transport.dataReceived.emit(reply(s.profile, 0))
        val rx = s.entries.last()
        assertEquals("rx", rx.direction)
        assertEquals("команда принята", rx.status)
        assertEquals(4.0, rx.rttMs!!, 1.0)
        assertEquals(LinkState.OK, s.link.state)
        s.transport.dataReceived.emit(s.transport.written[0]) // a loopback echoes the frame itself
        assertEquals("эхо", s.entries.last().status)
    }

    @Test
    fun stopNowWhilePausedAndWhenClosed() {
        val s = setup()
        s.link.setPaused(true)
        s.link.sendStopNow()
        assertEquals(1, s.transport.written.size)
        s.transport.close("")
        s.link.sendStopNow()
        assertEquals(1, s.transport.written.size)
    }

    @Test
    fun fireAndForgetMode() {
        val s = setup { it.copy(waitForReply = false) }
        for (i in 0 until 3) s.link.sendCommand("SET_SPEED $i")
        waitUntil { s.transport.written.size == 3 }
        assertEquals(0, s.link.stats.timeouts)
    }

    @Test
    fun keepalive() {
        val s = setup { it.copy(keepalivePeriodMs = 50) }
        s.link.setKeepaliveEnabled(true)
        waitUntil { s.transport.written.isNotEmpty() }
        assertArrayEquals(bytes(0x04), decode(s.profile, s.transport.written[0]).payload)
    }

    @Test(expected = NotConnectedException::class)
    fun notConnected() {
        LinkManager(FakeTransport(), TestSupport.profile, sched).sendCommand("GET_TEL")
    }

    @Test
    fun keyboardDriveRampsAndStops() {
        val s = setup { it.copy(waitForReply = false) }
        val drive = DriveController(s.link, s.profile, sched)
        drive.press("forward")
        waitUntil { drive.output.values.speed == 127L }
        sched.advance(s.profile.drive.minIntervalMs + 20.0) // the latest value goes out at the next send slot
        drive.release("forward")
        waitUntil { drive.output.values.speed == 0L }
        sched.advance(60.0)
        val speeds = s.transport.written.map { decode(s.profile, it).payload[1].toInt() }
        assertEquals(0, speeds.last())
        val peak = speeds.indexOf(127)
        assertTrue(peak >= 0)
        assertEquals(speeds.subList(0, peak + 1).sorted(), speeds.subList(0, peak + 1))
    }

    @Test
    fun rampDoesNotFloodTheLink() {
        val s = setup { it.copy(waitForReply = false) }
        val drive = DriveController(s.link, s.profile, sched)
        drive.press("forward")
        sched.advance(500.0) // a full ramp: a new value on every 20 ms tick
        drive.release("forward")
        waitUntil { drive.output.values.speed == 0L }
        sched.advance(60.0)
        val sentAt = s.entries.filter { it.direction == "tx" }.map { it.time }
        assertTrue(sentAt.size <= 1 + 1000 / s.profile.drive.minIntervalMs)
        val gaps = sentAt.zipWithNext { a, b -> b - a }
        // Only the final stop may jump the interval.
        assertTrue(gaps.dropLast(1).all { it >= s.profile.drive.minIntervalMs - 5 })
        assertArrayEquals(bytes(0x03, 0, 0), decode(s.profile, s.transport.written.last()).payload)
    }

    @Test
    fun gamepadRampsWithSensitivity() {
        val s = setup { it.copy(waitForReply = false) }
        val drive = DriveController(s.link, s.profile, sched)
        drive.setSensitivity(1.0, 0.5) // steering at half the profile rate: 0.4 s to full lock
        drive.setGamepad(0.0, 1.0)
        sched.advance(100.0)
        assertTrue(drive.output.values.angle in 1..126)
        waitUntil { drive.output.values.angle == 127L }
        drive.setGamepad(0.0, 0.0) // released: recentres through the ramp, not a jump
        waitUntil { drive.output.values.angle == 0L }
        assertEquals("idle", drive.output.source)
    }

    @Test
    fun touchSticksDriveAndShowTheirSource() {
        val s = setup { it.copy(waitForReply = false) }
        val drive = DriveController(s.link, s.profile, sched)
        drive.setTouch(1.0, 0.0)
        waitUntil { drive.output.values.speed == 127L }
        assertEquals("touch", drive.output.source)
        drive.setTouch(0.0, 0.0)
        waitUntil { drive.output.values.speed == 0L }
        assertEquals("idle", drive.output.source)
    }

    @Test
    fun emergencyLatchesSticks() {
        val s = setup { it.copy(waitForReply = false) }
        val drive = DriveController(s.link, s.profile, sched)
        drive.setGamepad(1.0, 0.0)
        drive.setTouch(1.0, 0.0)
        waitUntil { drive.output.values.speed == 127L }
        drive.emergencyStop()
        sched.advance(60.0)
        assertEquals(0L, drive.output.values.speed) // sticks still held, but ignored
        drive.setGamepad(0.0, 0.0)
        drive.setGamepad(0.5, 0.0)
        waitUntil { drive.output.values.speed == 64L }
    }

    @Test
    fun macroRunsAndStopsTheCar() {
        val s = setup { it.copy(waitForReply = false) }
        val drive = DriveController(s.link, s.profile, sched)
        val runner = MacroRunner(s.link, drive, sched)
        var done: Pair<Boolean, String>? = null
        runner.finished.connect { done = it }
        runner.run(flatten(parseMacro("forward 0.1 speed=50 angle=-100\nsend LED 1")))
        waitUntil { done != null }
        assertEquals(true to "выполнен", done)
        sched.advance(60.0)
        val payloads = s.transport.written.map { decode(s.profile, it).payload.toList() }
        assertTrue(payloads.contains(bytes(0x03, 64, -127).toList()))
        assertTrue(payloads.contains(bytes(0xFE, 1).toList()))
        assertEquals(bytes(0x03, 0, 0).toList(), payloads.last())
    }

    @Test
    fun manualInputAbortsMacro() {
        val s = setup { it.copy(waitForReply = false) }
        val drive = DriveController(s.link, s.profile, sched)
        val runner = MacroRunner(s.link, drive, sched)
        var done: Pair<Boolean, String>? = null
        runner.finished.connect { done = it }
        runner.run(flatten(parseMacro("forward 5")))
        sched.advance(100.0)
        drive.press("left")
        assertEquals(false to "прерван вручную", done)
        drive.setTouch(0.0, 0.0)
    }

    @Test
    fun loopbackEndToEnd() {
        val loop = LoopbackTransport(sched)
        val transport = RoutingTransport(mapOf("loop" to loop))
        val profile = fast(TestSupport.profile) { it.copy(replyTimeoutMs = 500) }
        val link = LinkManager(transport, profile, sched)
        var opened = false
        transport.opened.connect { opened = true }
        transport.open(PortInfo.LOOP)
        waitUntil { opened }
        link.sendCommand("GET_TEL")
        waitUntil { link.state == LinkState.OK }

        val tester = EchoTester(transport, link, sched)
        var result: Pair<EchoStats, String>? = null
        tester.finished.connect { result = it }
        tester.start(count = 5, size = 32, intervalMs = 5, timeoutMs = 500, text = false)
        waitUntil(5000.0) { result != null }
        val (stats, message) = result!!
        assertEquals(listOf(5, 0, 0), listOf(stats.ok, stats.lost, stats.mismatched))
        assertEquals("завершён", message)
        assertFalse(link.paused)

        var closed = false
        transport.closed.connect { closed = true }
        transport.close()
        assertTrue(closed)
        assertEquals(LinkState.CLOSED, link.state)
    }

    @Test
    fun echoTextBlocksEndWithNewline() {
        val block = com.rccar.controller.runtime.makeEchoPayload(3, 16, text = true)
        assertEquals(16, block.size)
        assertTrue(String(block).startsWith("ECHO00003 "))
        assertEquals('\n'.code.toByte(), block.last())
    }
}
