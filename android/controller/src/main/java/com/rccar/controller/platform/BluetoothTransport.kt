package com.rccar.controller.platform

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import com.rccar.controller.runtime.KIND_BLUETOOTH
import com.rccar.controller.runtime.PortInfo
import com.rccar.controller.runtime.Scheduler
import com.rccar.controller.runtime.Transport
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Bluetooth SPP client to a paired HC-05: the phone's counterpart of the PC's Bluetooth COM port.
 *
 * Connecting and reading block, so each runs on its own thread; writes go through a single-thread
 * executor. Every result is handed to the runtime thread through [Scheduler.post], and the
 * [generation] counter makes results of an abandoned connection harmless.
 */
@SuppressLint("MissingPermission") // MainActivity asks for BLUETOOTH_CONNECT before connecting
class BluetoothTransport(context: Context, private val scheduler: Scheduler) : Transport() {
    private val appContext = context.applicationContext

    private enum class State { CLOSED, CONNECTING, OPEN }

    private var state = State.CLOSED
    private var current: PortInfo? = null
    @Volatile private var generation = 0
    /**
     * The socket the current attempt is connecting; closing it aborts connect(). Stored and taken
     * under [pendingLock] together with the generation check, so a cancel either finds the socket
     * or the attempt sees it was cancelled, and an abandoned attempt never stores its socket.
     */
    private var pending: BluetoothSocket? = null
    private val pendingLock = Any()
    private var socket: BluetoothSocket? = null
    private var writer: ExecutorService? = null

    override val isOpen get() = state == State.OPEN
    override val isConnecting get() = state == State.CONNECTING
    override val port get() = current

    override fun open(port: PortInfo) {
        if (state != State.CLOSED) return
        val gen = ++generation
        state = State.CONNECTING
        current = port
        opening.emit(port)
        Thread({
            val result: Any = try {
                connect(port.device, gen)
            } catch (e: Exception) {
                e
            }
            scheduler.post { onConnectResult(port, gen, result) }
        }, "bt-connect").start()
    }

    private fun onConnectResult(port: PortInfo, gen: Int, result: Any) {
        if (gen != generation || state != State.CONNECTING) {
            (result as? Closeable)?.let(::closeQuietly) // cancelled meanwhile
            return
        }
        if (result is BluetoothSocket) {
            socket = result
            writer = Executors.newSingleThreadExecutor { r -> Thread(r, "bt-write") }
            state = State.OPEN
            startReader(result, gen)
            opened.emit(port)
        } else {
            state = State.CLOSED
            current = null
            openFailed.emit(describe(result as Exception))
        }
    }

    override fun cancelOpen() {
        if (state != State.CONNECTING) return
        val connecting = synchronized(pendingLock) {
            generation++
            pending.also { pending = null }
        }
        state = State.CLOSED
        current = null
        closeQuietly(connecting)
        openFailed.emit(CANCELLED)
    }

    override fun close(reason: String) {
        when (state) {
            State.CONNECTING -> cancelOpen()
            State.OPEN -> shutdown(reason)
            State.CLOSED -> Unit
        }
    }

    override fun write(data: ByteArray): Boolean {
        val out = socket
        val executor = writer
        if (state != State.OPEN || out == null || executor == null || data.isEmpty()) return false
        val copy = data.copyOf()
        val gen = generation
        executor.execute {
            try {
                out.outputStream.write(copy)
                out.outputStream.flush()
            } catch (e: IOException) {
                scheduler.post { if (gen == generation && state == State.OPEN) shutdown("ошибка передачи: ${e.message}") }
            }
        }
        dataSent.emit(copy)
        return true
    }

    private fun shutdown(reason: String) {
        generation++
        state = State.CLOSED
        val s = socket
        socket = null
        // Let queued bytes (the stop command) leave before the socket closes.
        writer?.let { executor ->
            executor.execute { closeQuietly(s) }
            executor.shutdown()
        } ?: closeQuietly(s)
        writer = null
        // A write stuck on Bluetooth flow control would hold the queued close back; don't wait for it long.
        if (s != null) scheduler.schedule(SHUTDOWN_GRACE_MS) { closeQuietly(s) }
        closed.emit(reason)
        current = null
    }

    // ------------------------------------------------------------------ background threads

    private fun connect(address: String, gen: Int): BluetoothSocket {
        val adapter: BluetoothAdapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw IOException("на этом устройстве нет Bluetooth")
        if (!adapter.isEnabled) throw IOException("Bluetooth выключен")
        if (!BluetoothAdapter.checkBluetoothAddress(address)) throw IOException("неверный адрес устройства: $address")
        val device = adapter.getRemoteDevice(address)
        try {
            adapter.cancelDiscovery() // discovery slows connecting down a lot
        } catch (e: SecurityException) {
            // Android 12+ wants BLUETOOTH_SCAN for this; we only use paired devices and don't ask for it.
        }
        // HC-05 usually takes the standard secure SPP socket; the other two help some phones and clones.
        val attempts = listOf<() -> BluetoothSocket>(
            { device.createRfcommSocketToServiceRecord(SPP_UUID) },
            { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) },
            { createChannelSocket(device) },
        )
        var firstError: Exception? = null
        for (make in attempts) {
            if (gen != generation) throw IOException(CANCELLED)
            val s = try {
                make()
            } catch (e: Exception) {
                if (firstError == null) firstError = e
                continue
            }
            val stored = synchronized(pendingLock) {
                (gen == generation).also { live -> if (live) pending = s }
            }
            if (!stored) { // cancelled between creating the socket and storing it
                closeQuietly(s)
                throw IOException(CANCELLED)
            }
            try {
                s.connect()
                return s
            } catch (e: IOException) {
                closeQuietly(s)
                if (gen != generation) throw IOException(CANCELLED)
                if (firstError == null) firstError = e
            } finally {
                // An abandoned attempt must not clear the socket of a newer one.
                synchronized(pendingLock) { if (pending === s) pending = null }
            }
        }
        throw firstError ?: IOException("не удалось подключиться")
    }

    /** RFCOMM channel 1 directly, the classic workaround for "read failed, socket might closed". */
    private fun createChannelSocket(device: BluetoothDevice): BluetoothSocket {
        val method = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
        return method.invoke(device, 1) as BluetoothSocket
    }

    private fun startReader(s: BluetoothSocket, gen: Int) {
        Thread({
            val buf = ByteArray(1024)
            try {
                val input = s.inputStream
                while (true) {
                    val n = input.read(buf) // blocks; -1 or IOException when the link drops
                    if (n < 0) break
                    if (n > 0) {
                        val chunk = buf.copyOf(n)
                        scheduler.post { if (gen == generation && state == State.OPEN) dataReceived.emit(chunk) }
                    }
                }
            } catch (e: IOException) {
                // connection lost or closed by us
            }
            scheduler.post { if (gen == generation && state == State.OPEN) shutdown("связь с устройством прервана") }
        }, "bt-read").start()
    }

    private fun describe(e: Exception): String = when (e) {
        is SecurityException -> "нет разрешения на использование Bluetooth"
        is IOException -> {
            val message = e.message.orEmpty()
            if (message.contains("read failed") || message.contains("timeout") || message.contains("closed")) {
                "устройство не ответило — машинка выключена, далеко или уже подключена к другому устройству ($message)"
            } else {
                message.ifEmpty { "ошибка Bluetooth" }
            }
        }
        else -> e.message ?: e.javaClass.simpleName
    }

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val SHUTDOWN_GRACE_MS = 500L

        private fun closeQuietly(c: Closeable?) {
            try {
                c?.close()
            } catch (e: IOException) {
            }
        }

        /** Paired devices, HC-05-like names first. Needs BLUETOOTH_CONNECT on Android 12+. */
        fun pairedDevices(context: Context): List<PortInfo> {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
            val devices = try {
                adapter.bondedDevices.orEmpty()
            } catch (e: SecurityException) {
                return emptyList()
            }
            return devices
                .map { PortInfo(it.address, (try { it.name } catch (e: SecurityException) { null }) ?: "", KIND_BLUETOOTH) }
                .sortedWith(compareBy({ !looksLikeCar(it.description) }, { it.description.lowercase() }))
        }

        private fun looksLikeCar(name: String): Boolean {
            val n = name.uppercase()
            return n.startsWith("HC-") || n.contains("RC") || n.contains("CAR") || n.contains("BT")
        }
    }
}
