package com.rccar.controller.ui

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.Spinner
import com.rccar.controller.runtime.KIND_BLUETOOTH
import com.rccar.controller.runtime.KIND_LABELS
import com.rccar.controller.runtime.KIND_LOOP
import com.rccar.controller.runtime.KIND_USB
import com.rccar.controller.runtime.LinkState
import com.rccar.controller.runtime.LinkStats
import com.rccar.controller.runtime.PortInfo
import java.util.Locale

private val KIND_COLORS = mapOf(KIND_USB to Palette.BLUE, KIND_BLUETOOTH to Palette.PURPLE, KIND_LOOP to Palette.TEAL)

private val STATE_VIEW = mapOf(
    LinkState.CLOSED to (Palette.GREY to "Нет подключения"),
    LinkState.CONNECTING to (Palette.YELLOW to "Подключение…"),
    LinkState.OPEN to (Palette.YELLOW to "Подключено, ответов пока нет"),
    LinkState.OK to (Palette.GREEN to "Связь есть"),
    LinkState.LOST to (Palette.RED to "Связь потеряна"),
)

/** Top bar: device choice, connect button, link indicators (connection_bar.py). */
class ConnectionBar(context: Context) : LinearLayout(context) {
    var onConnect: (PortInfo) -> Unit = {}
    var onDisconnect: () -> Unit = {}
    var onRefresh: () -> Unit = {}
    var onKeepalive: (Boolean) -> Unit = {}
    var onMenu: (View) -> Unit = {}
    var onStop: () -> Unit = {}

    private var state = LinkState.CLOSED
    private var ports: List<PortInfo> = emptyList()
    private var noDevicesHint = ""
    private val spinner: Spinner = context.spinner(emptyList())
    private val refreshButton = context.button("⟳") { onRefresh() }
    private val connectButton = context.button("Подключить") { onConnectClicked() }
    private val menuButton: Button
    private val led = StatusLed(context)
    private val statusLabel = context.label("", 14f)
    private val statsLabel = context.label("", 12f, Palette.GREY)
    private val badge = context.label("—", 12f, 0xFFFFFFFF.toInt(), bold = true)
    private var suppressKeepalive = false
    val keepaliveCheck: CheckBox = context.checkBox("Опрос", false) { if (!suppressKeepalive) onKeepalive(it) }
    private val stopButton: Button

    init {
        orientation = VERTICAL
        setBackgroundColor(Palette.PANEL)
        val pad = context.dp(4)
        setPadding(pad, pad, pad, pad)
        menuButton = context.button("⋮") {}
        menuButton.setOnClickListener { onMenu(it) }
        stopButton = context.button("СТОП") {}.apply {
            onPress { onStop() }
            setTextColor(0xFFFFFFFF.toInt())
            setTypeface(typeface, Typeface.BOLD)
            background = rounded(Palette.RED, context.dp(6).toFloat())
        }
        badge.gravity = Gravity.CENTER
        badge.setPadding(context.dp(8), context.dp(2), context.dp(8), context.dp(2))

        val row1 = context.horizontal()
        row1.add(spinner, 0, WRAP, 1f)
        row1.add(refreshButton)
        row1.add(connectButton)
        row1.add(menuButton)
        val texts = context.vertical().apply {
            add(statusLabel)
            add(statsLabel)
        }
        val row2 = context.horizontal()
        row2.add(led, context.dp(14), context.dp(14), margin = context.dp(4))
        row2.add(texts, 0, WRAP, 1f)
        row2.add(badge, WRAP, WRAP, margin = context.dp(2))
        row2.add(keepaliveCheck)
        row2.add(stopButton, WRAP, context.dp(40), margin = context.dp(2))
        add(row1)
        add(row2)
        keepaliveCheck.setOnLongClickListener {
            context.info("Опрос связи", "Периодически отправлять запрос из профиля (link.keepalive_command), " +
                "чтобы следить за связью и получать телеметрию. Для эхо-теста лучше выключить.")
            true
        }
        setState(LinkState.CLOSED, null)
    }

    // ------------------------------------------------------------------ devices

    fun setPorts(ports: List<PortInfo>, select: String?, hint: String) {
        val current = select ?: selectedPort()?.device
        this.ports = ports
        noDevicesHint = hint
        spinner.setItems(ports.map { it.label })
        val index = ports.indexOfFirst { it.device.equals(current, ignoreCase = true) }
        if (index >= 0) spinner.setSelection(index, false)
        if (state == LinkState.CLOSED) setState(LinkState.CLOSED, null)
    }

    fun selectedPort(): PortInfo? = ports.getOrNull(spinner.selectedItemPosition)

    // ------------------------------------------------------------------ state

    fun setState(state: LinkState, port: PortInfo?) {
        this.state = state
        val (color, text) = STATE_VIEW.getValue(state)
        led.setColor(color)
        statusLabel.text = if (state == LinkState.CLOSED && noDevicesHint.isNotEmpty()) "$text. $noDevicesHint" else text
        val busy = state != LinkState.CLOSED
        spinner.isEnabled = !busy
        refreshButton.isEnabled = !busy
        connectButton.text = when (state) {
            LinkState.CONNECTING -> "Отменить"
            LinkState.CLOSED -> "Подключить"
            else -> "Отключить"
        }
        if (busy && port != null) {
            badge.text = KIND_LABELS[port.kind] ?: port.kind
            badge.background = rounded(KIND_COLORS[port.kind] ?: Palette.GREY, context.dp(9).toFloat())
        } else {
            badge.text = "—"
            badge.background = rounded(Palette.GREY, context.dp(9).toFloat())
        }
        if (!busy) statsLabel.text = ""
        statsLabel.visibility = if (statsLabel.text.isEmpty()) View.GONE else View.VISIBLE
    }

    fun setStats(stats: LinkStats) {
        if (state == LinkState.CLOSED) return
        val parts = mutableListOf<String>()
        stats.avgRttMs?.let { parts.add("RTT ${String.format(Locale.US, "%.0f", it)} мс") }
        parts.add("пакетов ↑${stats.txPackets} ↓${stats.rxPackets}")
        val errors = stats.timeouts + stats.badFrames + stats.nacks
        if (errors > 0) parts.add("ошибок $errors")
        statsLabel.text = parts.joinToString(" · ")
        statsLabel.visibility = View.VISIBLE
    }

    fun setKeepalive(checked: Boolean, enabled: Boolean) {
        suppressKeepalive = true
        keepaliveCheck.isChecked = checked
        keepaliveCheck.isEnabled = enabled
        suppressKeepalive = false
    }

    private fun onConnectClicked() {
        if (state == LinkState.CLOSED) {
            val port = selectedPort()
            if (port != null) onConnect(port) else context.info("Подключение", noDevicesHint.ifEmpty { "Нет устройств для подключения." })
        } else {
            onDisconnect()
        }
    }
}
