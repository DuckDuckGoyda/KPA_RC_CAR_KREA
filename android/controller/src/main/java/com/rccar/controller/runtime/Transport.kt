package com.rccar.controller.runtime

/**
 * The byte pipe to the car (rc_controller/runtime/transport.py), without the I/O itself.
 *
 * All signals are emitted on the runtime thread. Implementations: [LoopbackTransport] (loop://,
 * everything sent comes straight back) and the Android Bluetooth SPP client.
 */
const val KIND_BLUETOOTH = "bluetooth"
const val KIND_LOOP = "loop"
const val KIND_USB = "usb"

val KIND_LABELS = mapOf(KIND_BLUETOOTH to "Bluetooth", KIND_LOOP to "Петля", KIND_USB to "USB")

/** A device the user can connect to. [device] is a Bluetooth address or "loop://". */
data class PortInfo(val device: String, val description: String = "", val kind: String = KIND_BLUETOOTH) {
    val label: String
        get() = when (kind) {
            KIND_LOOP -> "Петля — проверка без машинки"
            else -> if (description.isNotEmpty()) "$description · $device" else device
        }

    companion object {
        const val LOOP_DEVICE = "loop://"
        val LOOP = PortInfo(LOOP_DEVICE, "петля", KIND_LOOP)
    }
}

abstract class Transport {
    val opening = Signal<PortInfo>()
    val opened = Signal<PortInfo>()
    val openFailed = Signal<String>()
    val closed = Signal<String>() // reason; "" when closed by the user
    val dataReceived = Signal<ByteArray>()
    val dataSent = Signal<ByteArray>()

    abstract val isOpen: Boolean
    abstract val isConnecting: Boolean
    abstract val port: PortInfo?

    abstract fun open(port: PortInfo)

    /** Forget a pending open; if it still succeeds, the connection is closed right away. */
    abstract fun cancelOpen()

    abstract fun close(reason: String = "")

    /** Queue bytes for sending; false if not connected. */
    abstract fun write(data: ByteArray): Boolean

    companion object {
        const val CANCELLED = "подключение отменено"
    }
}

/** loop://, like pyserial's: everything written comes back as received data. */
class LoopbackTransport(private val scheduler: Scheduler) : Transport() {
    private var open = false
    private var connecting = false
    private var current: PortInfo? = null
    private var generation = 0

    override val isOpen get() = open
    override val isConnecting get() = connecting
    override val port get() = current

    override fun open(port: PortInfo) {
        if (open || connecting) return
        generation++
        val gen = generation
        connecting = true
        current = port
        opening.emit(port)
        scheduler.post {
            if (gen != generation) return@post
            connecting = false
            open = true
            opened.emit(port)
        }
    }

    override fun cancelOpen() {
        if (connecting) {
            generation++
            connecting = false
            current = null
            openFailed.emit(CANCELLED)
        }
    }

    override fun close(reason: String) {
        if (connecting && !open) {
            cancelOpen()
            return
        }
        if (!open) return
        generation++
        open = false
        closed.emit(reason)
        current = null
    }

    override fun write(data: ByteArray): Boolean {
        if (!open || data.isEmpty()) return false
        val copy = data.copyOf()
        val gen = generation
        dataSent.emit(copy)
        scheduler.post { if (gen == generation && open) dataReceived.emit(copy) }
        return true
    }
}

/** One transport for the link that hands each connection to the right implementation by port kind. */
class RoutingTransport(private val routes: Map<String, Transport>) : Transport() {
    private var active: Transport? = null

    init {
        for (t in routes.values) {
            t.opening.connect { if (t === active) opening.emit(it) }
            t.opened.connect { if (t === active) opened.emit(it) }
            t.openFailed.connect { if (t === active) openFailed.emit(it) }
            t.closed.connect { if (t === active) closed.emit(it) }
            t.dataReceived.connect { if (t === active) dataReceived.emit(it) }
            t.dataSent.connect { if (t === active) dataSent.emit(it) }
        }
    }

    override val isOpen get() = active?.isOpen == true
    override val isConnecting get() = active?.isConnecting == true
    override val port get() = active?.port

    override fun open(port: PortInfo) {
        if (isOpen || isConnecting) return
        val target = routes[port.kind] ?: run {
            openFailed.emit("этот тип подключения не поддерживается")
            return
        }
        active = target
        target.open(port)
    }

    override fun cancelOpen() {
        active?.cancelOpen()
    }

    override fun close(reason: String) {
        active?.close(reason)
    }

    override fun write(data: ByteArray): Boolean = active?.write(data) == true
}
