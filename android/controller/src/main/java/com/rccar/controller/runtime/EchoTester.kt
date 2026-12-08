package com.rccar.controller.runtime

import kotlin.random.Random

/**
 * UART echo test (rc_controller/runtime/echo_test.py): send a block, expect exactly the same
 * bytes back. Doubles as the way to measure the real round-trip time of the link. While it runs,
 * packet traffic (keepalive, driving) is paused.
 */
class EchoStats(val total: Int = 0) {
    var sent = 0
    var ok = 0
    var mismatched = 0
    var lost = 0
    val rttsMs = mutableListOf<Double>()

    val rttMin: Double? get() = rttsMs.minOrNull()
    val rttMax: Double? get() = rttsMs.maxOrNull()
    val rttAvg: Double? get() = if (rttsMs.isEmpty()) null else rttsMs.average()
}

private const val ALNUM = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"

fun makeEchoPayload(index: Int, size: Int, text: Boolean, rng: Random = Random.Default): ByteArray {
    if (!text) return rng.nextBytes(size)
    val head = "ECHO%05d ".format(java.util.Locale.US, index)
    val bodyLen = maxOf(0, size - head.length - 1)
    val body = (1..bodyLen).map { ALNUM[rng.nextInt(ALNUM.length)] }.joinToString("")
    val line = (head + body).take(maxOf(1, size - 1))
    return line.toByteArray(Charsets.US_ASCII) + byteArrayOf('\n'.code.toByte())
}

/** index, result ("ok" | "mismatch" | "lost"), detail */
data class EchoSample(val index: Int, val result: String, val detail: String)

class EchoTester(private val transport: Transport, private val link: LinkManager, private val scheduler: Scheduler) {
    val sample = Signal<EchoSample>()
    val progress = Signal<EchoStats>()
    val finished = Signal<Pair<EchoStats, String>>()

    var running = false
        private set
    private var stats = EchoStats()
    private var expected = ByteArray(0)
    private val buffer = java.io.ByteArrayOutputStream()
    private var sentAt = 0.0
    private var index = 0
    private var intervalMs = 0L
    private var size = 0
    private var text = false
    private val rng = Random(System.nanoTime())

    private val timeout = Timer(scheduler, singleShot = true) { onTimeout() }
    private val next = Timer(scheduler, singleShot = true) { sendNext() }
    private val dataHandler: (ByteArray) -> Unit = { onData(it) }

    init {
        transport.closed.connect { stop("соединение закрыто") }
    }

    fun start(count: Int, size: Int, intervalMs: Int, timeoutMs: Int, text: Boolean) {
        if (running) return
        if (!transport.isOpen) throw NotConnectedException()
        stats = EchoStats(total = count)
        this.size = size
        this.intervalMs = intervalMs.toLong()
        this.text = text
        index = 0
        timeout.intervalMs = timeoutMs.toLong()
        running = true
        link.setPaused(true)
        transport.dataReceived.connect(dataHandler)
        sendNext()
    }

    fun stop(message: String = "остановлен") {
        if (!running) return
        running = false
        timeout.stop()
        next.stop()
        transport.dataReceived.disconnect(dataHandler)
        link.setPaused(false)
        finished.emit(stats to message)
    }

    private fun sendNext() {
        if (!running) return
        if (index >= stats.total) {
            stop("завершён")
            return
        }
        index += 1
        expected = makeEchoPayload(index, size, text, rng)
        buffer.reset()
        sentAt = scheduler.nowMs()
        try {
            link.sendRaw(expected, "echo")
        } catch (e: NotConnectedException) {
            stop("соединение закрыто")
            return
        }
        stats.sent += 1
        timeout.start()
    }

    private fun onData(chunk: ByteArray) {
        if (!running || !timeout.isActive) return // stray bytes between blocks, e.g. a late echo
        buffer.write(chunk)
        if (buffer.size() < expected.size) return
        timeout.stop()
        val rtt = scheduler.nowMs() - sentAt
        val got = buffer.toByteArray().copyOfRange(0, expected.size)
        if (got.contentEquals(expected)) {
            stats.ok += 1
            stats.rttsMs.add(rtt)
            sample.emit(EchoSample(index, "ok", "${com.rccar.controller.core.fixed(rtt, 1)} мс"))
        } else {
            stats.mismatched += 1
            val diff = got.indices.first { got[it] != expected[it] }
            sample.emit(EchoSample(index, "mismatch", "расхождение с байта ${diff + 1}"))
        }
        finishSample()
    }

    private fun onTimeout() {
        if (!running) return
        if (buffer.size() > 0) {
            stats.mismatched += 1
            sample.emit(EchoSample(index, "mismatch", "получено ${buffer.size()} из ${expected.size} байт"))
        } else {
            stats.lost += 1
            sample.emit(EchoSample(index, "lost", "нет ответа"))
        }
        finishSample()
    }

    private fun finishSample() {
        progress.emit(stats)
        next.start(intervalMs)
    }
}
