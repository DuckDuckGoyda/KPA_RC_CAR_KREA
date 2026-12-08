package com.rccar.controller.runtime

import com.rccar.controller.core.BadFrame
import com.rccar.controller.core.EncodedCommand
import com.rccar.controller.core.Frame
import com.rccar.controller.core.FrameParser
import com.rccar.controller.core.Junk
import com.rccar.controller.core.ParseEvent
import com.rccar.controller.core.Profile
import com.rccar.controller.core.ReplyInfo
import com.rccar.controller.core.decodeReply
import com.rccar.controller.core.describePayload
import com.rccar.controller.core.encodeCommand
import com.rccar.controller.core.hexByte
import com.rccar.controller.core.hexBytes

/**
 * Request/response link on top of the transport (rc_controller/runtime/link.py).
 *
 * - one request in flight at a time; the reply is matched by SQN;
 * - a request without a reply is retried (default 3 times, 1 s apart), each retry with a fresh SQN;
 * - several failed exchanges in a row mean the link is lost;
 * - periodic keepalive / telemetry request.
 *
 * Drive commands are coalesced: a newer one replaces a queued older one, and a failed drive
 * command is never retried once a newer one exists, so the car never receives stale speeds.
 */
val RETRYABLE_ACKS = setOf(2) // "CRC error" on the car side: the packet got mangled, send again

enum class LinkState { CLOSED, CONNECTING, OPEN, OK, LOST }

class NotConnectedException : IllegalStateException("порт не открыт — сначала подключитесь")

class LogEntry(
    val direction: String, // "tx" | "rx" | "event"
    val source: String, // terminal | button | drive | keepalive | macro | stop | echo | link
    val kind: String, // packet | raw | junk | bad | event
    val text: String,
    val data: ByteArray = ByteArray(0),
    val sqn: Int? = null,
    val status: String = "",
    val rttMs: Double? = null,
    val level: String = "info", // info | ok | warn | error
    val time: Long = System.currentTimeMillis(),
)

/** A decoded reply from the car (not an echo), for displays such as telemetry. */
class ReplyEvent(val command: EncodedCommand, val info: ReplyInfo, val late: Boolean = false, val time: Long)

class LinkStats {
    var txPackets = 0
    var rxPackets = 0
    var txBytes = 0L
    var rxBytes = 0L
    var timeouts = 0
    var badFrames = 0
    var nacks = 0
    var consecutiveFailures = 0
    var lastRttMs: Double? = null
    var avgRttMs: Double? = null
}

private class Request(
    val command: EncodedCommand,
    val source: String,
    var retriesLeft: Int,
    val coalesce: String?,
    val priority: Boolean,
) {
    var notBefore = 0.0
    var attempt = 0
    var sqn = -1
    var frame = ByteArray(0)
    var sentAt = 0.0
}

/** A stop frame written by [LinkManager.sendStopNow]: its reply is not awaited, but recognised. */
private class Unawaited(val command: EncodedCommand, val frame: ByteArray, val sentAt: Double)

/** Show text as text and binary as hex, whichever reads better. */
fun previewBytes(data: ByteArray, limit: Int = 64): String {
    val clipped = data.copyOfRange(0, minOf(limit, data.size))
    val printable = clipped.count { val b = it.toInt() and 0xFF; b in 32..126 || b == 9 || b == 10 || b == 13 }
    val more = if (data.size > limit) " … (+${data.size - limit} байт)" else ""
    if (clipped.isNotEmpty() && printable.toDouble() / clipped.size >= 0.8) {
        val text = clipped.map { val b = it.toInt() and 0xFF; if (b < 128) b.toChar() else '\uFFFD' }.joinToString("")
            .replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t")
        return "\"$text\"$more"
    }
    return hexBytes(clipped) + more
}

class LinkManager(private val transport: Transport, profile: Profile, private val scheduler: Scheduler) {
    val stateChanged = Signal<LinkState>()
    val logEntry = Signal<LogEntry>()
    val replyReceived = Signal<ReplyEvent>()
    val statsChanged = Signal<LinkStats>()

    var profile: Profile = profile
        private set
    var state: LinkState = LinkState.CLOSED
        private set
    var paused = false
        private set
    var keepaliveEnabled = profile.link.keepaliveEnabled
        private set
    var stats = LinkStats()
        private set

    private var parser = makeParser()
    private val queue = mutableListOf<Request>()
    private var inFlight: Request? = null
    private val recentTimeouts = LinkedHashMap<Int, Request>()
    private val recentSent = ArrayDeque<ByteArray>()
    private val unawaited = LinkedHashMap<Int, Unawaited>()
    private var sqn = 0

    private val replyTimer = Timer(scheduler, singleShot = true) { onReplyTimeout() }
    private val wakeTimer = Timer(scheduler, singleShot = true) { pump() }
    private val keepaliveTimer = Timer(scheduler) { onKeepalive() }
    private val staleTimer = Timer(scheduler, intervalMs = 50) { onStaleCheck() }

    init {
        transport.opening.connect { onOpening(it) }
        transport.opened.connect { onOpened(it) }
        transport.openFailed.connect { onOpenFailed(it) }
        transport.closed.connect { onClosed(it) }
        transport.dataReceived.connect { onData(it) }
    }

    val isOpen: Boolean get() = transport.isOpen

    // ------------------------------------------------------------------ public API

    fun setProfile(profile: Profile) {
        this.profile = profile
        parser = makeParser()
        dropAll()
        if (keepaliveTimer.isActive) keepaliveTimer.start(profile.link.keepalivePeriodMs.toLong())
        else keepaliveTimer.intervalMs = profile.link.keepalivePeriodMs.toLong()
    }

    fun setKeepaliveEnabled(enabled: Boolean) {
        keepaliveEnabled = enabled
        if (enabled && isOpen) onKeepalive()
    }

    /** Pause all packet traffic and parsing (used by the echo test). */
    fun setPaused(paused: Boolean) {
        if (paused == this.paused) return
        this.paused = paused
        parser.reset()
        if (paused) dropAll() else schedulePump()
    }

    /** Queue a command line. Throws CommandException or NotConnectedException. */
    fun sendCommand(
        text: String,
        source: String = "terminal",
        coalesce: String? = null,
        priority: Boolean = false,
        retries: Int? = null,
    ): EncodedCommand {
        val command = encodeCommand(profile, text)
        if (!isOpen) throw NotConnectedException()
        enqueue(Request(command, source, retries ?: profile.link.retries, coalesce, priority))
        return command
    }

    fun sendRaw(data: ByteArray, source: String = "terminal") {
        if (!isOpen) throw NotConnectedException()
        if (transport.write(data)) {
            stats.txBytes += data.size
            log("tx", source, "raw", previewBytes(data), data = data)
            statsChanged.emit(stats)
        }
    }

    /** Drop everything queued and send the profile's stop commands first. */
    fun emergencyStop() {
        queue.clear()
        inFlight?.retriesLeft = 0
        if (!isOpen) return
        log("event", "stop", "event", "аварийная остановка", level = "warn")
        profile.drive.stop.forEachIndexed { i, template ->
            try {
                sendCommand(template, "stop", coalesce = "stop$i", priority = true)
            } catch (e: IllegalArgumentException) { // the profile was validated; belt and braces
                log("event", "stop", "event", "не удалось отправить стоп: ${e.message}", level = "error")
            } catch (e: NotConnectedException) {
                log("event", "stop", "event", "не удалось отправить стоп: ${e.message}", level = "error")
            }
        }
    }

    /**
     * Write the profile's stop commands to the transport right now, past the queue, a request
     * awaiting its reply and the echo-test pause. For the last moment before the connection
     * closes, when a queued stop would be dropped unsent. No reply is awaited.
     */
    fun sendStopNow() {
        if (!isOpen) return
        for (template in profile.drive.stop) {
            val command = try {
                encodeCommand(profile, template)
            } catch (e: IllegalArgumentException) {
                continue // the profile was validated; belt and braces
            }
            val sqn = this.sqn
            this.sqn = (this.sqn + 1) % profile.packet.sqnModulo
            val frame = profile.packet.encode(sqn, command.payload)
            if (!transport.write(frame)) return
            stats.txPackets += 1
            stats.txBytes += frame.size
            remember(frame)
            unawaited[sqn] = Unawaited(command, frame, scheduler.nowMs())
            while (unawaited.size > 32) unawaited.remove(unawaited.keys.first())
            log("tx", "stop", "packet", command.text, data = frame, sqn = sqn, status = "без ожидания ответа", level = "warn")
        }
        statsChanged.emit(stats)
    }

    /** Put an application event (macro started, echo test result, ...) into the log. */
    fun logEvent(text: String, source: String = "link", level: String = "info") {
        log("event", source, "event", text, level = level)
    }

    fun hasPending(source: String): Boolean =
        inFlight?.source == source || queue.any { it.source == source }

    // ------------------------------------------------------------------ queue

    private fun enqueue(request: Request) {
        if (request.coalesce != null) queue.removeAll { it.coalesce == request.coalesce }
        insert(request)
        schedulePump()
    }

    private fun insert(request: Request) {
        if (request.priority) queue.add(queue.count { it.priority }, request) else queue.add(request)
    }

    private fun retryLater(request: Request) {
        request.retriesLeft -= 1
        request.notBefore = scheduler.nowMs() + profile.link.retryIntervalMs
        insert(request)
    }

    private fun schedulePump() {
        // Coalesce bursts of enqueues into one pump on the next event-loop pass.
        if (!wakeTimer.isActive || wakeTimer.remainingMs() > 0) wakeTimer.start(0)
    }

    private fun pump() {
        while (isOpen && !paused && inFlight == null && queue.isNotEmpty()) {
            val now = scheduler.nowMs()
            val ready = queue.firstOrNull { it.notBefore <= now }
            if (ready == null) {
                val waitMs = queue.minOf { it.notBefore } - now
                wakeTimer.start(maxOf(1L, waitMs.toLong() + 1))
                return
            }
            queue.remove(ready)
            transmit(ready)
        }
    }

    private fun transmit(request: Request) {
        val packet = profile.packet
        val sqn = this.sqn
        this.sqn = (this.sqn + 1) % packet.sqnModulo
        val frame = packet.encode(sqn, request.command.payload)
        request.sqn = sqn
        request.frame = frame
        request.attempt += 1
        request.sentAt = scheduler.nowMs()
        if (!transport.write(frame)) return // transport closed itself; onClosed cleans up
        stats.txPackets += 1
        stats.txBytes += frame.size
        remember(frame)
        val status = if (request.attempt > 1) "повтор ${request.attempt - 1}" else ""
        log("tx", request.source, "packet", request.command.text, data = frame, sqn = sqn, status = status)
        if (profile.link.waitForReply) {
            inFlight = request
            replyTimer.start(profile.link.replyTimeoutMs.toLong())
        }
        statsChanged.emit(stats)
    }

    private fun dropAll() {
        queue.clear()
        inFlight = null
        replyTimer.stop()
        wakeTimer.stop()
    }

    private fun superseded(request: Request): Boolean =
        request.coalesce != null && queue.any { it.coalesce == request.coalesce }

    // ------------------------------------------------------------------ receive

    private fun onData(chunk: ByteArray) {
        stats.rxBytes += chunk.size
        if (!paused) for (event in parser.feed(chunk)) handleEvent(event)
        statsChanged.emit(stats)
    }

    private fun onStaleCheck() {
        for (event in parser.flushStale()) handleEvent(event)
    }

    private fun handleEvent(event: ParseEvent) {
        when (event) {
            is Frame -> onFrame(event)
            is BadFrame -> {
                stats.badFrames += 1
                val text = when (event.reason) {
                    "crc" -> "ошибка CRC: в пакете 0x${hexByte(event.raw.last().toInt())}, расчёт 0x${hexByte(event.expectedCrc ?: 0)}"
                    "length" -> "недопустимое значение LEN = ${event.raw.last().toInt() and 0xFF}"
                    else -> "пакет оборвался (не хватает байт)"
                }
                log("rx", "link", "bad", text, data = event.raw, level = "error")
            }
            is Junk -> log("rx", "link", "junk", previewBytes(event.data), data = event.data)
        }
    }

    private fun onFrame(frame: Frame) {
        stats.rxPackets += 1
        val now = scheduler.nowMs()
        val request = inFlight

        if (request != null && frame.sqn == request.sqn) {
            replyTimer.stop()
            inFlight = null
            val rtt = now - request.sentAt
            if (frame.raw.contentEquals(request.frame)) {
                log(
                    "rx", request.source, "packet", "эхо: ${describePayload(profile, frame.payload)}",
                    data = frame.raw, sqn = frame.sqn, status = "эхо", rttMs = rtt, level = "ok",
                )
                markAlive(rtt)
            } else {
                val info = decodeReply(profile, request.command.spec, frame.payload)
                if (!info.ok) stats.nacks += 1
                log(
                    "rx", request.source, "packet", "${request.command.name} → ${info.summary()}",
                    data = frame.raw, sqn = frame.sqn, status = if (info.ack != null) info.ackText else "пусто",
                    rttMs = rtt, level = if (info.ok) "ok" else "error",
                )
                markAlive(rtt)
                replyReceived.emit(ReplyEvent(request.command, info, time = scheduler.wallMs()))
                if (info.ack in RETRYABLE_ACKS && request.retriesLeft > 0 && !superseded(request)) retryLater(request)
            }
            schedulePump()
            return
        }

        val direct = unawaited[frame.sqn]
        if (direct != null && !frame.raw.contentEquals(direct.frame)) { // the car answers a direct stop
            unawaited.remove(frame.sqn)
            val rtt = now - direct.sentAt
            val info = decodeReply(profile, direct.command.spec, frame.payload)
            log(
                "rx", "stop", "packet", "${direct.command.name} → ${info.summary()}",
                data = frame.raw, sqn = frame.sqn, status = if (info.ack != null) info.ackText else "пусто",
                rttMs = rtt, level = if (info.ok) "ok" else "error",
            )
            markAlive(rtt)
            replyReceived.emit(ReplyEvent(direct.command, info, time = scheduler.wallMs()))
            return
        }

        val late = recentTimeouts.remove(frame.sqn)
        if (late != null) {
            val rtt = now - late.sentAt
            val info = decodeReply(profile, late.command.spec, frame.payload)
            val echo = frame.raw.contentEquals(late.frame)
            val text = if (echo) "эхо" else info.summary()
            log(
                "rx", late.source, "packet", "опоздавший ответ на ${late.command.name}: $text",
                data = frame.raw, sqn = frame.sqn, status = "опоздал", rttMs = rtt, level = "warn",
            )
            markAlive(null)
            if (!echo) replyReceived.emit(ReplyEvent(late.command, info, late = true, time = scheduler.wallMs()))
        } else if (recentSent.any { it.contentEquals(frame.raw) }) {
            log(
                "rx", "link", "packet", "эхо: ${describePayload(profile, frame.payload)}",
                data = frame.raw, sqn = frame.sqn, status = "эхо", level = "ok",
            )
            markAlive(null)
        } else {
            val info = decodeReply(profile, null, frame.payload)
            log(
                "rx", "link", "packet", "пакет без запроса: ${info.summary()}",
                data = frame.raw, sqn = frame.sqn, status = "без запроса", level = "warn",
            )
        }
    }

    private fun onReplyTimeout() {
        val request = inFlight ?: return
        inFlight = null
        stats.timeouts += 1
        stats.consecutiveFailures += 1
        recentTimeouts[request.sqn] = request
        while (recentTimeouts.size > 32) recentTimeouts.remove(recentTimeouts.keys.first())

        val link = profile.link
        val retry = request.retriesLeft > 0 && !superseded(request)
        val tail = if (retry) ", повтор через ${link.retryIntervalMs} мс" else ""
        log(
            "event", request.source, "event", "нет ответа на ${request.command.name} за ${link.replyTimeoutMs} мс$tail",
            sqn = request.sqn, status = "таймаут", level = "warn",
        )
        if (retry) retryLater(request)
        if (stats.consecutiveFailures >= link.lostAfterFailures && state != LinkState.LOST) {
            setState(LinkState.LOST)
            log("event", "link", "event", "связь потеряна: машинка не отвечает", level = "error")
        }
        statsChanged.emit(stats)
        schedulePump()
    }

    /** Frames we sent lately, to recognise them when a loopback (or a confused module) echoes them back. */
    private fun remember(frame: ByteArray) {
        recentSent.addLast(frame)
        while (recentSent.size > 32) recentSent.removeFirst()
    }

    private fun markAlive(rtt: Double?) {
        stats.consecutiveFailures = 0
        if (rtt != null) {
            stats.lastRttMs = rtt
            val avg = stats.avgRttMs
            stats.avgRttMs = if (avg == null) rtt else avg * 0.8 + rtt * 0.2
        }
        if (state != LinkState.OK) {
            if (state == LinkState.LOST) log("event", "link", "event", "связь восстановлена", level = "ok")
            setState(LinkState.OK)
        }
    }

    // ------------------------------------------------------------------ keepalive

    private fun onKeepalive() {
        val command = profile.link.keepaliveCommand
        if (!(isOpen && keepaliveEnabled && command.isNotEmpty() && !paused)) return
        if (hasPending("keepalive")) return
        try {
            sendCommand(command, "keepalive", coalesce = "keepalive", retries = 0)
        } catch (e: IllegalArgumentException) {
        } catch (e: NotConnectedException) {
        }
    }

    // ------------------------------------------------------------------ transport events

    private fun onOpening(port: PortInfo) {
        setState(LinkState.CONNECTING)
        log("event", "link", "event", "подключение к ${port.description.ifEmpty { port.device }} (${KIND_LABELS[port.kind]})…")
    }

    private fun onOpened(port: PortInfo) {
        sqn = 0 // spec: SQN starts from 0 at the beginning of a session
        parser = makeParser()
        recentTimeouts.clear()
        recentSent.clear()
        unawaited.clear()
        stats = LinkStats()
        setState(LinkState.OPEN)
        log("event", "link", "event", "подключено: ${port.description.ifEmpty { port.device }} (${KIND_LABELS[port.kind]})", level = "ok")
        keepaliveTimer.start(profile.link.keepalivePeriodMs.toLong())
        staleTimer.start()
        statsChanged.emit(stats)
    }

    private fun onOpenFailed(message: String) {
        setState(LinkState.CLOSED)
        log("event", "link", "event", "не удалось подключиться: $message", level = "error")
    }

    private fun onClosed(reason: String) {
        dropAll()
        keepaliveTimer.stop()
        staleTimer.stop()
        parser.reset()
        setState(LinkState.CLOSED)
        val text = if (reason.isNotEmpty()) "соединение закрыто: $reason" else "соединение закрыто"
        log("event", "link", "event", text, level = if (reason.isNotEmpty()) "error" else "info")
    }

    // ------------------------------------------------------------------ helpers

    private fun makeParser() = FrameParser(profile.packet, frameTimeoutMs = profile.link.frameTimeoutMs.toDouble(), clockMs = { scheduler.nowMs() })

    private fun setState(state: LinkState) {
        if (state != this.state) {
            this.state = state
            stateChanged.emit(state)
        }
    }

    private fun log(
        direction: String,
        source: String,
        kind: String,
        text: String,
        data: ByteArray = ByteArray(0),
        sqn: Int? = null,
        status: String = "",
        rttMs: Double? = null,
        level: String = "info",
    ) {
        logEntry.emit(LogEntry(direction, source, kind, text, data, sqn, status, rttMs, level, scheduler.wallMs()))
    }
}
