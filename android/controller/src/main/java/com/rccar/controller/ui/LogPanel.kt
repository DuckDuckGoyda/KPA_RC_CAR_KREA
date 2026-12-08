package com.rccar.controller.ui

import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import com.rccar.controller.core.hexBytes
import com.rccar.controller.runtime.LogEntry
import com.rccar.controller.runtime.SessionCsv
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

val LOG_SOURCE_NAMES = mapOf(
    "terminal" to "терминал",
    "button" to "кнопка",
    "drive" to "движение",
    "keepalive" to "опрос",
    "macro" to "макрос",
    "stop" to "стоп",
    "echo" to "эхо-тест",
    "link" to "связь",
)
private val LEVEL_COLORS = mapOf("ok" to Palette.GREEN, "warn" to Palette.ORANGE, "error" to Palette.RED)
private const val MAX_ROWS = 20_000
private const val TRIM_ROWS = 2_000

/** Command log: every packet, reply, timeout and event (log_panel.py). */
class LogPanel(context: Context) : LinearLayout(context) {
    /** Asks the activity to save the given entries as CSV through the system file picker. */
    var onSave: (List<LogEntry>) -> Unit = {}

    private val entries = ArrayList<LogEntry>()
    private val visible = ArrayList<LogEntry>() // the adapter's list: changed only right before notifyDataSetChanged
    private val pending = ArrayList<LogEntry>() // appended since the last refresh
    private val hiddenSources = mutableSetOf<String>()
    private var hideJunk = false
    private var search = ""
    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = Runnable { flush() }
    private val list = ListView(context)
    private val autoscroll: CheckBox
    private val adapter = Adapter()

    init {
        orientation = VERTICAL
        val pad = context.dp(4)
        setPadding(pad, pad, pad, pad)
        val filters = context.horizontal()
        for ((label, source) in listOf("Движение" to "drive", "Опрос" to "keepalive", "Макросы" to "macro", "Эхо-тест" to "echo")) {
            filters.add(context.checkBox(label, true) { on ->
                if (on) hiddenSources.remove(source) else hiddenSources.add(source)
                refilter()
            })
        }
        filters.add(context.checkBox("Вне пакетов", true) { on -> hideJunk = !on; refilter() })
        autoscroll = filters.add(context.checkBox("Автопрокрутка", true))
        val scroll = HorizontalScrollView(context).apply { addView(filters) }
        add(scroll)

        val tools = context.horizontal()
        val searchEdit = context.editText("Поиск…")
        searchEdit.onTextChanged { search = it.trim().lowercase(); refilter() }
        tools.add(searchEdit, 0, WRAP, 1f)
        tools.add(context.button("Очистить") {
            pending.clear()
            entries.clear()
            refilter()
        })
        tools.add(context.button("Сохранить…") { onSave(entries + pending) })
        add(tools)

        list.adapter = adapter
        list.isFastScrollEnabled = true
        list.transcriptMode = AbsListView.TRANSCRIPT_MODE_DISABLED
        list.divider = null
        add(list, MATCH, 0, 1f)
    }

    fun append(entry: LogEntry) {
        pending.add(entry)
        if (pending.size == 1) handler.postDelayed(refresh, 100) // batch: 10-20 entries a second while driving
    }

    /** Move pending entries into the list; the ListView is told in the same step. */
    private fun flush() {
        handler.removeCallbacks(refresh)
        if (pending.isEmpty()) return
        entries.addAll(pending)
        if (entries.size > MAX_ROWS) {
            entries.subList(0, entries.size - (MAX_ROWS - TRIM_ROWS)).clear()
            rebuildVisible()
        } else {
            pending.filterTo(visible) { accepts(it) }
        }
        pending.clear()
        adapter.notifyDataSetChanged()
        if (autoscroll.isChecked && visible.isNotEmpty()) list.setSelection(visible.size - 1)
    }

    private fun accepts(entry: LogEntry): Boolean {
        if (entry.source in hiddenSources) return false
        if (hideJunk && entry.kind == "junk") return false
        if (search.isNotEmpty()) {
            val haystack = "${entry.text} ${entry.status} ${hexBytes(entry.data)}".lowercase()
            return search in haystack
        }
        return true
    }

    private fun rebuildVisible() {
        visible.clear()
        entries.filterTo(visible) { accepts(it) }
    }

    private fun refilter() {
        handler.removeCallbacks(refresh)
        entries.addAll(pending)
        pending.clear()
        if (entries.size > MAX_ROWS) entries.subList(0, entries.size - (MAX_ROWS - TRIM_ROWS)).clear()
        rebuildVisible()
        adapter.notifyDataSetChanged()
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = visible.size
        override fun getItem(position: Int) = visible[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = (convertView as? Row) ?: Row(context)
            row.bind(visible[position])
            return row
        }
    }

    private inner class Row(context: Context) : LinearLayout(context) {
        private val main = context.label("", 13f)
        private val bytes = context.label("", 11f, Palette.GREY).apply { typeface = Typeface.MONOSPACE }

        init {
            orientation = VERTICAL
            setPadding(context.dp(4), context.dp(3), context.dp(4), context.dp(3))
            add(main)
            add(bytes)
        }

        fun bind(e: LogEntry) {
            val parts = mutableListOf(time.format(Date(e.time)), SessionCsv.DIRECTIONS[e.direction] ?: "", LOG_SOURCE_NAMES[e.source] ?: e.source)
            if (e.sqn != null) parts.add("#${e.sqn}")
            parts.add(e.text)
            if (e.status.isNotEmpty()) parts.add("· ${e.status}")
            e.rttMs?.let { parts.add("· ${String.format(Locale.US, "%.1f", it)} мс") }
            main.text = parts.filter { it.isNotEmpty() }.joinToString("  ")
            main.setTextColor(LEVEL_COLORS[e.level] ?: Palette.TEXT)
            if (e.data.isEmpty()) {
                bytes.visibility = View.GONE
            } else {
                bytes.visibility = View.VISIBLE
                bytes.text = hexBytes(e.data)
            }
            setBackgroundColor(
                when {
                    e.level == "error" -> Palette.ERROR_ROW
                    e.status == "эхо" -> Palette.ECHO_ROW
                    else -> 0
                }
            )
        }
    }
}
