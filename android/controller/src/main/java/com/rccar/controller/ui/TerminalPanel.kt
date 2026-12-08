package com.rccar.controller.ui

import android.app.AlertDialog
import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.Spinner
import com.rccar.controller.core.CommandException
import com.rccar.controller.core.Profile
import com.rccar.controller.core.decodeEscapes
import com.rccar.controller.core.hexBytes
import com.rccar.controller.core.parseHexBytes
import com.rccar.controller.runtime.LinkManager
import com.rccar.controller.runtime.NotConnectedException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val MODE_COMMAND = 0
private const val MODE_TEXT = 1
private const val MODE_HEX = 2
private const val VIEW_AUTO = 0
private const val VIEW_HEX = 2
private val LINE_ENDINGS = listOf("без окончания" to "", "CR  \\r" to "\r", "LF  \\n" to "\n", "CR+LF  \\r\\n" to "\r\n")

/** UTF-8 with hardly any control characters (other than line breaks and tabs). */
fun looksLikeText(data: ByteArray): Boolean {
    val text = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(data)).toString()
    } catch (e: CharacterCodingException) {
        return false
    }
    val controls = text.count { it.code < 32 && it !in "\r\n\t" }
    return controls * 10 <= text.length
}

/** codecs.getincrementaldecoder("utf-8")(errors="replace") */
class IncrementalUtf8 {
    private val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var leftover = ByteArray(0)

    fun decode(data: ByteArray): String {
        val input = ByteBuffer.wrap(leftover + data)
        val out = CharBuffer.allocate(input.remaining() * 2 + 4)
        decoder.decode(input, out, false)
        leftover = ByteArray(input.remaining()).also { input.get(it) }
        out.flip()
        return out.toString()
    }
}

/** Built-in UART terminal: protocol commands, text or raw hex (terminal_panel.py). */
class TerminalPanel(context: Context, private val link: LinkManager) : LinearLayout(context) {
    private var profile: Profile = link.profile
    private val decoder = IncrementalUtf8()
    private var rxLineOpen = false
    private var lastCr = false
    private val history = mutableListOf<Pair<Int, String>>()
    private var historyPosition = 0
    private val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val output = ConsoleView(context)
    private val viewMode: Spinner = context.spinner(listOf("Авто", "Текст", "HEX"))
    private val timestamps: CheckBox = context.checkBox("Время", true)
    private val inputMode: Spinner
    private val lineEnding: Spinner = context.spinner(LINE_ENDINGS.map { it.first }, 3)
    private val input = AutoCompleteTextView(context)
    private val commandNames = ArrayAdapter<String>(context, android.R.layout.simple_dropdown_item_1line, mutableListOf())

    init {
        orientation = VERTICAL
        val pad = context.dp(4)
        setPadding(pad, pad, pad, pad)

        val top = context.horizontal()
        top.add(context.label("Приём:"))
        top.add(viewMode)
        top.add(timestamps)
        top.add(View(context), 0, 1, 1f)
        top.add(context.button("Очистить") { output.clear(); rxLineOpen = false })
        add(top)
        output.setBackgroundColor(Palette.PANEL)
        output.hint = "Здесь появятся принятые и отправленные данные"
        add(output, MATCH, 0, 1f)

        inputMode = context.spinner(listOf("Команда", "Текст", "HEX")) { onModeChanged(it) }
        input.apply {
            isSingleLine = true
            typeface = android.graphics.Typeface.MONOSPACE
            threshold = 1
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setOnEditorActionListener { _, action, event ->
                if (action == EditorInfo.IME_ACTION_SEND || (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) {
                    submit()
                    true
                } else {
                    false
                }
            }
            setOnKeyListener { _, keyCode, event -> onHistoryKey(keyCode, event) }
        }
        val modes = context.horizontal()
        modes.add(inputMode)
        modes.add(lineEnding)
        modes.add(View(context), 0, 1, 1f)
        modes.add(context.button("Команды…") { showSnippets() })
        add(modes)
        val bottom = context.horizontal()
        bottom.add(input, 0, WRAP, 1f)
        bottom.add(context.button("Отправить") { submit() })
        add(bottom)

        setProfile(link.profile)
        onModeChanged(MODE_COMMAND)
    }

    fun setProfile(profile: Profile) {
        this.profile = profile
        commandNames.clear()
        commandNames.addAll(profile.commands.map { it.name })
    }

    // ------------------------------------------------------------------ receiving

    fun onRx(data: ByteArray) {
        val view = viewMode.selectedItemPosition
        if (view == VIEW_HEX || (view == VIEW_AUTO && !looksLikeText(data))) {
            rxLineOpen = false
            writeLine(null, "← " + hexBytes(data))
            return
        }
        val text = decoder.decode(data)
        val chunk = StringBuilder()
        fun flush() {
            if (chunk.isNotEmpty()) {
                output.append(chunk.toString())
                chunk.clear()
            }
        }
        for (ch in text) {
            if (ch == '\n' && lastCr) {
                lastCr = false
                continue
            }
            lastCr = ch == '\r'
            if (ch == '\r' || ch == '\n') {
                if (!rxLineOpen) {
                    flush()
                    openRxLine()
                }
                rxLineOpen = false
                continue
            }
            if (!rxLineOpen) {
                flush()
                openRxLine()
            }
            chunk.append(if (ch == '\t' || ch.code >= 32) ch.toString() else "⟨%02X⟩".format(Locale.US, ch.code))
        }
        flush()
    }

    private fun openRxLine() {
        if (!output.isEmpty) output.append("\n")
        output.append(prefix() + "← ")
        rxLineOpen = true
    }

    private fun prefix() = if (timestamps.isChecked) stamp.format(Date()) + "  " else ""

    private fun writeLine(color: Int?, text: String) {
        rxLineOpen = false
        if (!output.isEmpty) output.append("\n")
        output.append(prefix() + text, color)
    }

    // ------------------------------------------------------------------ sending

    private fun submit() {
        val text = input.text.toString()
        if (text.isBlank()) return
        val mode = inputMode.selectedItemPosition
        if (history.lastOrNull() != mode to text) history.add(mode to text)
        historyPosition = history.size
        try {
            if (mode == MODE_COMMAND) {
                val command = link.sendCommand(text, "terminal")
                writeLine(Palette.BLUE, "→ ${command.text}    (CMD = ${hexBytes(command.payload)})")
            } else {
                val data = if (mode == MODE_TEXT) {
                    decodeEscapes(text) + LINE_ENDINGS[lineEnding.selectedItemPosition].second.toByteArray(Charsets.ISO_8859_1)
                } else {
                    val cleaned = text.replace(",", " ").replace("0x", "").replace("0X", "")
                    parseHexBytes(cleaned) ?: throw CommandException("HEX: ожидались пары шестнадцатеричных цифр, например AC 53 04")
                }
                if (data.isEmpty()) throw CommandException("нечего отправлять")
                link.sendRaw(data, "terminal")
                writeLine(Palette.BLUE, "→ " + if (mode == MODE_TEXT) text else hexBytes(data))
            }
        } catch (e: CommandException) {
            writeLine(Palette.RED, "✗ ${e.message}")
            return
        } catch (e: NotConnectedException) {
            writeLine(Palette.RED, "✗ ${e.message}")
            return
        }
        input.setText("")
    }

    private fun onModeChanged(mode: Int) {
        lineEnding.visibility = if (mode == MODE_TEXT) View.VISIBLE else View.GONE
        if (mode == MODE_COMMAND) input.setAdapter(commandNames) else input.setAdapter<ArrayAdapter<String>>(null)
        input.hint = when (mode) {
            MODE_COMMAND -> "SS_SA 50 -20   или   0x05 1 2"
            MODE_TEXT -> "текст, \\r \\n \\t \\xNN"
            else -> "AC 53 04 00 01 04 AB"
        }
    }

    private fun onHistoryKey(keyCode: Int, event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || history.isEmpty() || input.isPopupShowing) return false
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> historyPosition = maxOf(0, historyPosition - 1)
            KeyEvent.KEYCODE_DPAD_DOWN -> historyPosition = minOf(history.size, historyPosition + 1)
            else -> return false
        }
        val item = history.getOrNull(historyPosition)
        if (item != null) inputMode.setSelection(item.first)
        input.setText(item?.second ?: "")
        input.setSelection(input.text.length)
        return true
    }

    /** History first, then the profile's commands; a tap puts the text into the input line. */
    private fun showSnippets() {
        val items = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        for ((mode, text) in history.asReversed().distinct().take(15)) {
            items.add("↺ $text")
            actions.add { inputMode.setSelection(mode); put(text) }
        }
        for (spec in profile.commands) {
            items.add(spec.signature + if (spec.description.isNotEmpty()) " — ${spec.description}" else "")
            actions.add { inputMode.setSelection(MODE_COMMAND); put(spec.name + if (spec.params.isNotEmpty()) " " else "") }
        }
        AlertDialog.Builder(context)
            .setTitle("Команды профиля «${profile.name}»")
            .setItems(items.toTypedArray()) { _, which -> actions[which]() }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun put(text: String) {
        input.setText(text)
        input.setSelection(text.length)
        input.requestFocus()
    }
}
