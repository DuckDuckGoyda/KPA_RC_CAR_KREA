package com.rccar.controller.ui

import android.content.Context
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.rccar.controller.runtime.EchoSample
import com.rccar.controller.runtime.EchoStats
import com.rccar.controller.runtime.EchoTester
import com.rccar.controller.runtime.NotConnectedException
import java.util.Locale

private const val ECHO_INTRO =
    "Программа отправляет блоки данных и ждёт, что машинка вернёт их без изменений " +
        "(прошивка в режиме эха). Проверяются целостность данных и время отклика (RTT) " +
        "для текущего соединения. На время теста опрос и команды движения приостанавливаются."

private fun ms(value: Double?): String = if (value == null) "—" else String.format(Locale.US, "%.1f мс", value)

/** Echo test tab: checks that the car sends back exactly what it received (echo_panel.py). */
class EchoPanel(context: Context, private val tester: EchoTester) : LinearLayout(context) {
    var onFinished: (String, Boolean) -> Unit = { _, _ -> } // summary, success

    /**
     * Called before a run. Returns how many milliseconds to wait before starting, e.g. while a
     * moving car is told to stop (the test pauses the link, so nothing else would stop it).
     */
    var beforeStart: () -> Long = { 0L }

    private val count: EditText = context.numberEdit(100)
    private val size: EditText = context.numberEdit(16)
    private val interval: EditText = context.numberEdit(20)
    private val timeout: EditText = context.numberEdit(1000)
    private val kind: Spinner = context.spinner(listOf("Случайные байты", "Текст (ASCII + \\n)"))
    private val startButton: Button
    private val stopButton: Button
    private val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
    private val values = LinkedHashMap<String, TextView>()
    private val details = ConsoleView(context, maxChars = 60_000)

    init {
        orientation = VERTICAL
        val content = context.vertical(context.dp(8))
        content.add(context.hint(ECHO_INTRO))

        content.add(context.section("Параметры"))
        content.add(formRow("Количество блоков:", count, ""))
        content.add(formRow("Размер блока:", size, "байт"))
        content.add(formRow("Пауза между блоками:", interval, "мс"))
        content.add(formRow("Ожидание ответа:", timeout, "мс"))
        val kindRow = context.horizontal()
        kindRow.add(context.label("Данные:"), 0, WRAP, 1f)
        kindRow.add(kind, 0, WRAP, 1.4f)
        content.add(kindRow)

        startButton = context.button("▶ Начать") { start() }
        stopButton = context.button("■ Остановить") { tester.stop("остановлен") }
        stopButton.isEnabled = false
        val buttons = context.horizontal()
        buttons.add(startButton)
        buttons.add(stopButton)
        buttons.add(progress, 0, WRAP, 1f, margin = context.dp(4))
        content.add(buttons)

        content.add(context.section("Результат"))
        for ((key, label) in listOf(
            "sent" to "Отправлено",
            "ok" to "Совпало",
            "mismatched" to "Искажено",
            "lost" to "Без ответа",
            "rtt" to "RTT мин / сред / макс",
        )) {
            val row = context.horizontal()
            row.add(context.label("$label:"), 0, WRAP, 1f)
            val value = context.label("—", bold = true)
            values[key] = value
            row.add(value, 0, WRAP, 1.4f)
            content.add(row)
        }

        details.hint = "Здесь появятся блоки с ошибками"
        details.setBackgroundColor(Palette.PANEL)
        details.isNestedScrollingEnabled = true
        content.add(details, MATCH, context.dp(200), margin = context.dp(2))

        val scroll = ScrollView(context)
        scroll.addView(content, LayoutParams(MATCH, WRAP))
        add(scroll, MATCH, 0, 1f)

        tester.progress.connect { showStats(it) }
        tester.sample.connect { onSample(it) }
        tester.finished.connect { (stats, message) -> onDone(stats, message) }
    }

    private fun formRow(title: String, edit: EditText, unit: String): LinearLayout {
        val row = context.horizontal()
        row.add(context.label(title), 0, WRAP, 1f)
        row.add(edit, 0, WRAP, 1f)
        row.add(context.label(unit).apply { minWidth = context.dp(40) }, WRAP, WRAP, margin = context.dp(4))
        return row
    }

    private fun start() {
        val delay = beforeStart()
        if (delay <= 0) {
            begin()
            return
        }
        startButton.isEnabled = false
        postDelayed({
            startButton.isEnabled = true
            if (!tester.running) start() // checks again: the car may have been driven meanwhile
        }, delay)
    }

    private fun begin() {
        val n = count.intValue(100, 1, 100_000)
        val blockSize = size.intValue(16, 1, 1024)
        val pause = interval.intValue(20, 0, 10_000)
        val wait = timeout.intValue(1000, 10, 60_000)
        // Show the values actually used (clamped to their ranges).
        count.setText(n.toString())
        size.setText(blockSize.toString())
        interval.setText(pause.toString())
        timeout.setText(wait.toString())

        details.clear()
        progress.max = n
        progress.progress = 0
        showStats(EchoStats(total = n))
        try {
            tester.start(n, blockSize, pause, wait, kind.selectedItemPosition == 1)
        } catch (e: NotConnectedException) {
            details.append("✗ ${e.message}\n", Palette.RED)
            return
        }
        if (tester.running) {
            startButton.isEnabled = false
            stopButton.isEnabled = true
        }
    }

    private fun showStats(stats: EchoStats) {
        values.getValue("sent").text = stats.sent.toString()
        values.getValue("ok").text = stats.ok.toString()
        values.getValue("mismatched").text = stats.mismatched.toString()
        values.getValue("lost").text = stats.lost.toString()
        values.getValue("rtt").text = "${ms(stats.rttMin)} / ${ms(stats.rttAvg)} / ${ms(stats.rttMax)}"
        values.getValue("ok").setTextColor(if (stats.ok > 0) Palette.GREEN else Palette.GREY)
        val bad = stats.mismatched + stats.lost
        for (key in listOf("mismatched", "lost")) values.getValue(key).setTextColor(if (bad > 0) Palette.RED else Palette.GREY)
        progress.progress = stats.ok + stats.mismatched + stats.lost
    }

    private fun onSample(sample: EchoSample) {
        if (sample.result != "ok") {
            val label = if (sample.result == "mismatch") "искажён" else "потерян"
            details.append("блок ${sample.index}: $label — ${sample.detail}\n")
        }
    }

    private fun onDone(stats: EchoStats, message: String) {
        startButton.isEnabled = true
        stopButton.isEnabled = false
        showStats(stats)
        val summary = "эхо-тест $message: совпало ${stats.ok} из ${stats.sent}, искажено ${stats.mismatched}, " +
            "без ответа ${stats.lost}, RTT сред. ${ms(stats.rttAvg)}"
        val ok = stats.sent > 0 && stats.ok == stats.sent
        details.append(summary + "\n", if (ok) Palette.GREEN else Palette.RED)
        onFinished(summary, ok)
    }
}
