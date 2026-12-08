package com.rccar.controller.core

/**
 * Binary packet framing from the course protocol (rc_controller/protocol/framing.py).
 *
 *     SYNC(2) | LEN | SQN | ADDR | PAYLOAD ... | CRC
 *
 * LEN counts every byte after itself (SQN .. CRC). The CRC covers LEN .. last payload byte.
 * In a command packet PAYLOAD is CODE + PARAM; in a reply it is ACK + DATA.
 */
const val HEADER_AFTER_LEN = 2 // SQN + ADDR
const val CRC_SIZE = 1

data class PacketFormat(
    val sync: List<Int> = listOf(0xAC, 0x53),
    val address: Int = 1,
    val crc: Crc8 = Crc8.DEFAULT,
    val sqnModulo: Int = 255,
    val minLen: Int = 4,
    val maxLen: Int = 253,
) {
    init {
        require(sync.isNotEmpty()) { "sync word must not be empty" }
        require(sqnModulo in 1..256) { "sqn_modulo must be within 1..256" }
        require(address in 0..0xFF) { "address must fit in one byte" }
        require(minLen >= HEADER_AFTER_LEN + CRC_SIZE && minLen <= maxLen && maxLen <= 0xFF) { "invalid LEN limits" }
    }

    val syncBytes: ByteArray get() = ByteArray(sync.size) { sync[it].toByte() }

    val maxPayload: Int get() = maxLen - HEADER_AFTER_LEN - CRC_SIZE

    fun encode(sqn: Int, payload: ByteArray, address: Int? = null): ByteArray {
        val length = HEADER_AFTER_LEN + payload.size + CRC_SIZE
        require(length >= minLen) { "packet too short: LEN=$length, minimum $minLen" }
        require(length <= maxLen) { "packet too long: LEN=$length, maximum $maxLen" }
        val addr = address ?: this.address
        val body = byteArrayOf(length.toByte(), sqn.toByte(), addr.toByte()) + payload
        return syncBytes + body + byteArrayOf(crc.compute(body).toByte())
    }
}

sealed class ParseEvent

/** A packet with a valid sync word, LEN and CRC. */
class Frame(val raw: ByteArray, val length: Int, val sqn: Int, val address: Int, val payload: ByteArray) : ParseEvent()

/** Something that started with the sync word but failed validation: reason is "crc", "length" or "incomplete". */
class BadFrame(val raw: ByteArray, val reason: String, val expectedCrc: Int? = null) : ParseEvent()

/** Bytes outside any packet (text, AT replies, echoed garbage...). */
class Junk(val data: ByteArray) : ParseEvent()

/**
 * Incremental parser: feed it whatever the port delivers, get events back.
 *
 * A partial packet that stops growing for [frameTimeoutMs] is reported as incomplete and the
 * parser resynchronises right after its sync word, so a lost byte cannot wedge the stream.
 */
class FrameParser(
    val fmt: PacketFormat = PacketFormat(),
    private val frameTimeoutMs: Double = 100.0,
    private val clockMs: () -> Double = { System.nanoTime() / 1e6 },
    private val maxBuffer: Int = 4096,
) {
    private var buf = ByteArray(0)
    private var partialSince: Double? = null

    fun reset() {
        buf = ByteArray(0)
        partialSince = null
    }

    val pending: ByteArray get() = buf.copyOf()

    fun feed(data: ByteArray): List<ParseEvent> {
        if (data.isNotEmpty()) {
            buf += data
            partialSince = clockMs()
        }
        val events = scan()
        if (buf.size > maxBuffer) {
            events.add(Junk(buf.copyOf()))
            reset()
        }
        return events
    }

    /** Drop a partial packet that has been waiting too long. */
    fun flushStale(): List<ParseEvent> {
        val since = partialSince
        if (buf.isEmpty() || since == null) return emptyList()
        if (clockMs() - since < frameTimeoutMs) return emptyList()
        val event = if (buf.startsWith(fmt.syncBytes)) BadFrame(buf.copyOf(), "incomplete") else Junk(buf.copyOf())
        reset()
        return listOf(event)
    }

    private fun scan(): MutableList<ParseEvent> {
        val events = mutableListOf<ParseEvent>()
        val sync = fmt.syncBytes
        val header = sync.size + 1
        while (buf.isNotEmpty()) {
            val idx = indexOf(buf, sync)
            if (idx < 0) {
                val keep = syncPrefixAtEnd(buf, sync)
                val cut = buf.size - keep
                if (cut > 0) {
                    events.add(Junk(buf.copyOfRange(0, cut)))
                    buf = buf.copyOfRange(cut, buf.size)
                }
                break
            }
            if (idx > 0) {
                events.add(Junk(buf.copyOfRange(0, idx)))
                buf = buf.copyOfRange(idx, buf.size)
            }
            if (buf.size < header) break
            val length = buf[sync.size].toInt() and 0xFF
            if (length < fmt.minLen || length > fmt.maxLen) {
                events.add(BadFrame(buf.copyOfRange(0, header), "length"))
                buf = buf.copyOfRange(sync.size, buf.size)
                continue
            }
            val total = header + length
            if (buf.size < total) break
            val raw = buf.copyOfRange(0, total)
            val crc = fmt.crc.compute(raw, sync.size, total - 1)
            if (crc != (raw[total - 1].toInt() and 0xFF)) {
                events.add(BadFrame(raw, "crc", expectedCrc = crc))
                // The sync word may have been a coincidence inside other data,
                // so only skip the sync itself and rescan the rest.
                buf = buf.copyOfRange(sync.size, buf.size)
                continue
            }
            val body = raw.copyOfRange(sync.size, total - 1)
            events.add(
                Frame(
                    raw = raw,
                    length = length,
                    sqn = body[1].toInt() and 0xFF,
                    address = body[2].toInt() and 0xFF,
                    payload = body.copyOfRange(3, body.size),
                )
            )
            buf = buf.copyOfRange(total, buf.size)
        }
        if (buf.isEmpty()) partialSince = null
        return events
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    /** Length of the longest proper prefix of [sync] that ends [data]. */
    private fun syncPrefixAtEnd(data: ByteArray, sync: ByteArray): Int {
        for (size in minOf(sync.size - 1, data.size) downTo 1) {
            var match = true
            for (k in 0 until size) if (data[data.size - size + k] != sync[k]) { match = false; break }
            if (match) return size
        }
        return 0
    }
}
