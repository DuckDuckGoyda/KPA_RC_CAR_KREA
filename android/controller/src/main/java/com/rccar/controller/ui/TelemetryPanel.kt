package com.rccar.controller.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.rccar.controller.runtime.ReplyEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val STALE_S = 3.0
private const val AGE_TICK_MS = 500L

private const val TELEMETRY_HINT =
    "Здесь появятся данные из ответов машинки, например на GET_TEL. " +
        "Включите «Опрос» — запрос будет уходить раз в секунду."

/** The latest decoded reply of each command, readable at a glance (telemetry_panel.py). */
class TelemetryPanel(context: Context) : LinearLayout(context) {
    private val groups = LinkedHashMap<String, Group>()
    private val hintLabel = context.hint(TELEMETRY_HINT)
    private val content = context.vertical()
    private val handler = Handler(Looper.getMainLooper())
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val tick = object : Runnable {
        override fun run() {
            updateAges()
            handler.postDelayed(this, AGE_TICK_MS)
        }
    }

    init {
        orientation = VERTICAL
        val inner = context.vertical(context.dp(8))
        inner.add(hintLabel)
        inner.add(content)
        val scroll = ScrollView(context)
        scroll.addView(inner, LayoutParams(MATCH, WRAP))
        add(scroll, MATCH, 0, 1f)
    }

    fun clear() {
        groups.clear()
        content.removeAllViews()
        hintLabel.visibility = View.VISIBLE
    }

    fun onReply(event: ReplyEvent) {
        val values = event.info.values
        if (values.isEmpty()) return
        val name = event.command.name
        val group = groups.getOrPut(name) { Group(context, name).also { content.add(it) } }
        group.time = event.time

        val maskName = values.firstOrNull { it.spec.validMask }?.spec?.name ?: ""
        val shown = values.filter { !it.spec.validMask }
        while (group.rows.size > shown.size) group.rows.removeAt(group.rows.size - 1).detach()
        shown.forEachIndexed { index, value ->
            val row = group.rows.getOrNull(index) ?: Row(context).also {
                group.rows.add(it)
                group.add(it)
            }
            var tip = value.spec.description.ifEmpty { value.spec.name }
            val invalid = value.valid == false
            if (invalid) tip += "\nнедостоверно: бит ${value.spec.validBit} в $maskName = 0"
            row.bind(value.spec.name, value.text, tip, invalid)
        }
        group.late.visibility = if (event.late) View.VISIBLE else View.GONE

        hintLabel.visibility = View.GONE
        updateAges()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, AGE_TICK_MS)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    private fun updateAges() {
        val now = System.currentTimeMillis()
        for (group in groups.values) {
            val age = (now - group.time) / 1000.0
            group.age.text = if (age < 60) {
                String.format(Locale.US, "%.1f с назад", maxOf(0.0, age)).replace(".", ",")
            } else {
                clock.format(Date(group.time))
            }
            group.age.setTextColor(if (age > STALE_S) Palette.GREY else Palette.TEXT)
        }
    }

    private inner class Group(context: Context, name: String) : LinearLayout(context) {
        var time = 0L
        val rows = mutableListOf<Row>()
        val age: TextView = context.label("", 13f)
        val late: TextView = context.hint("ответ пришёл после таймаута")

        init {
            orientation = VERTICAL
            setPadding(0, context.dp(6), 0, context.dp(6))
            val header = context.horizontal()
            header.add(context.label(name, 15f, bold = true), 0, WRAP, 1f)
            header.add(age)
            add(header)
            add(late)
            late.visibility = View.GONE
        }
    }

    private inner class Row(context: Context) : LinearLayout(context) {
        private val nameLabel = context.label("", 14f)
        private val valueLabel = context.label("", 14f).apply { gravity = Gravity.END }
        private var tip = ""

        init {
            orientation = HORIZONTAL
            setPadding(context.dp(10), context.dp(2), 0, context.dp(2))
            add(nameLabel, 0, WRAP, 1f)
            add(valueLabel, 0, WRAP, 1f)
            setOnLongClickListener {
                context.info(nameLabel.text.toString(), tip)
                true
            }
        }

        fun bind(name: String, value: String, tip: String, invalid: Boolean) {
            nameLabel.text = name
            valueLabel.text = value
            this.tip = tip
            val color = if (invalid) Palette.GREY else Palette.TEXT
            nameLabel.setTextColor(color)
            valueLabel.setTextColor(color)
        }
    }
}
