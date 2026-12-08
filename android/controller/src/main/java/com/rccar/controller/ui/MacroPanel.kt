package com.rccar.controller.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.Html
import android.text.InputType
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import com.rccar.controller.core.FlatStep
import com.rccar.controller.core.MacroException
import com.rccar.controller.core.NEW_MACRO_TEMPLATE
import com.rccar.controller.core.Profile
import com.rccar.controller.core.encodeCommand
import com.rccar.controller.core.flatten
import com.rccar.controller.core.parseMacro
import com.rccar.controller.core.totalDuration
import com.rccar.controller.platform.Storage
import java.io.File
import java.io.IOException
import java.util.Locale

private const val EDITOR_INPUT_TYPE =
    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
private const val VALIDATE_DELAY_MS = 250L
private const val ERROR_LINE_COLOR = 0xFFFFCDD2.toInt() // RED lighter(175)
private const val RUN_LINE_COLOR = 0xFFD1C4E9.toInt() // PURPLE lighter(175)

private const val MENU_DELETE = 1
private const val MENU_RENAME = 2
private const val MENU_IMPORT = 3
private const val MENU_EXPORT = 4
private const val MENU_CHEAT = 5

private const val CHEAT_SHEET = """<tt>вперёд 1.5 скорость=80 угол=-20</tt> — ехать вперёд 1,5 с<br>
<tt>назад 2</tt> — назад 2 с<br>
<tt>стоп 1</tt> — остановиться и стоять 1 с<br>
<tt>тормоз 0.5</tt> — торможение (drive.brake в профиле)<br>
<tt>пауза 1</tt> — ничего не отправлять 1 с<br>
<tt>скорость 70</tt> — скорость по умолчанию, %<br>
<tt>команда LED 0</tt> — любая команда протокола<br>
<tt>текст "AT\r\n"</tt>, <tt>hex AC 53</tt> — сырые данные<br>
<tt>повтор 3</tt> … <tt>конец</tt> — повторить блок<br>
<tt># …</tt> — комментарий<br><br>
<font color="#9e9e9e">Время: <tt>1.5</tt>, <tt>1,5с</tt>, <tt>500мс</tt>. Английские слова тоже
работают (forward, backward, stop, brake, wait, send, repeat, end).<br>
Кнопка СТОП, джойстик, геймпад или Esc прерывает макрос; в конце машинка останавливается.</font>"""

/** Macro tab: list of macro files, editor with live validation, run / stop (macro_panel.py). */
class MacroPanel(context: Context, private val directory: File, profile: Profile) : LinearLayout(context) {
    var onRun: (List<FlatStep>, String) -> Unit = { _, _ -> } // flat steps, macro name
    var onStopRequested: () -> Unit = {}
    var onImportRequested: () -> Unit = {} // activity opens the system file picker
    var onExportRequested: (String, String) -> Unit = { _, _ -> } // file name (with .txt), text

    var modified = false
        private set

    private var profile: Profile = profile
    private var files: List<File> = emptyList()
    private var current: File? = null
    private var currentIndex = -1
    private var loading = false
    private var running = false
    private var flat: List<FlatStep> = emptyList()
    private var errorLine: Int? = null
    private var runLine: Int? = null
    private var errorSpan: BackgroundColorSpan? = null
    private var runSpan: BackgroundColorSpan? = null

    private val handler = Handler(Looper.getMainLooper())
    private val validateLater = Runnable { validate() }

    private val spinner: Spinner
    private val newButton: Button
    private val menuButton: Button
    private val title = context.label("", 15f, bold = true)
    private val editor = EditText(context)
    private val status = context.label("", 13f)
    private val saveButton: Button
    private val runButton: Button
    private val stopButton: Button
    private val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
    private val progressLabel = context.hint("")
    private val stepLabel = context.hint("")
    private val cheat: TextView

    init {
        orientation = VERTICAL
        val pad = context.dp(4)
        setPadding(pad, pad, pad, pad)

        spinner = context.spinner(emptyList()) { onSelect(it) }
        newButton = context.button("Новый") { newMacro() }
        menuButton = context.button("⋮") {}
        menuButton.setOnClickListener { showMenu(it) }
        val top = context.horizontal()
        top.add(spinner, 0, WRAP, 1f)
        top.add(newButton)
        top.add(menuButton)
        add(top)
        add(title)

        editor.apply {
            typeface = Typeface.MONOSPACE
            textSize = 14f
            gravity = Gravity.TOP or Gravity.START
            inputType = EDITOR_INPUT_TYPE
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setHorizontallyScrolling(false)
            isVerticalScrollBarEnabled = true
        }
        editor.onTextChanged { onTextChanged() }
        add(editor, MATCH, 0, 1f)
        add(status)

        saveButton = context.button("Сохранить") { save() }
        runButton = context.button("▶ Запустить") { runCurrent() }
        stopButton = context.button("■ Стоп") { onStopRequested() }
        stopButton.isEnabled = false
        val buttons = context.horizontal()
        buttons.add(saveButton)
        buttons.add(View(context), 0, 1, 1f)
        buttons.add(runButton)
        buttons.add(stopButton)
        add(buttons)

        val progressRow = context.horizontal()
        progress.max = 1
        progressRow.add(progress, 0, WRAP, 1f)
        progressRow.add(progressLabel, WRAP, WRAP, margin = context.dp(4))
        add(progressRow)
        add(stepLabel)

        cheat = context.label(Html.fromHtml(CHEAT_SHEET, Html.FROM_HTML_MODE_LEGACY), 13f).apply {
            setPadding(context.dp(6), context.dp(6), context.dp(6), context.dp(6))
            background = rounded(Palette.PANEL, context.dp(6).toFloat())
            visibility = View.GONE
        }
        add(cheat)

        reloadList()
    }

    // ------------------------------------------------------------------ files

    fun setProfile(profile: Profile) {
        this.profile = profile
        validate()
    }

    fun reloadList(select: String? = null) {
        directory.mkdirs()
        val target = select ?: current?.nameWithoutExtension
        files = directory.listFiles { f -> f.isFile && f.name.endsWith(".txt", ignoreCase = true) }
            .orEmpty()
            .sortedBy { it.nameWithoutExtension.lowercase() }
        var index = files.indexOfFirst { it.nameWithoutExtension == target }
        if (index < 0 && files.isNotEmpty()) index = 0
        currentIndex = index
        spinner.setItems(files.map { it.nameWithoutExtension })
        if (index >= 0) {
            spinner.setSelection(index, false)
            load(files[index])
        } else {
            load(null)
        }
    }

    private fun onSelect(position: Int) {
        if (position == currentIndex || position !in files.indices) return
        val file = files[position]
        if (file == current) {
            currentIndex = position
            return
        }
        confirmDiscard({
            currentIndex = position
            load(file)
        }, {
            spinner.setSelection(currentIndex, false)
        })
    }

    private fun load(file: File?) {
        handler.removeCallbacks(validateLater)
        loading = true
        current = file
        if (file == null) {
            editor.setText("")
            editor.isEnabled = false
        } else {
            val text = try {
                file.readText(Charsets.UTF_8).removePrefix("﻿").replace("\r\n", "\n").replace('\r', '\n')
            } catch (e: IOException) {
                "# не удалось открыть файл: ${e.message}"
            }
            editor.setText(text)
            editor.isEnabled = true
        }
        loading = false
        setModified(false)
        validate()
    }

    fun save(): Boolean {
        val file = current ?: return false
        try {
            file.writeText(editor.text.toString(), Charsets.UTF_8)
        } catch (e: IOException) {
            context.info("Макросы", "Не удалось сохранить:\n${e.message}")
            return false
        }
        setModified(false)
        return true
    }

    private fun newMacro() {
        context.askText("Новый макрос", "Название:", check = { name ->
            Storage.fileNameProblem(name)
                ?: if (File(directory, "$name.txt").exists()) "Макрос с таким названием уже есть." else null
        }) { name ->
            confirmDiscard {
                try {
                    directory.mkdirs()
                    File(directory, "$name.txt").writeText(NEW_MACRO_TEMPLATE, Charsets.UTF_8)
                } catch (e: IOException) {
                    context.info("Новый макрос", "Не удалось создать файл:\n${e.message}")
                    return@confirmDiscard
                }
                current = null
                reloadList(select = name)
            }
        }
    }

    private fun deleteMacro() {
        val file = current ?: return
        if (running) return
        context.confirm("Удалить макрос", "Удалить «${file.nameWithoutExtension}»?", "Удалить") {
            if (!file.delete()) {
                context.info("Макросы", "Не удалось удалить:\n${file.path}")
                return@confirm
            }
            current = null
            setModified(false)
            reloadList()
        }
    }

    private fun renameMacro() {
        val file = current ?: return
        if (running) return
        val old = file.nameWithoutExtension
        context.askText("Переименовать макрос", "Новое название:", initial = old, check = { name ->
            Storage.fileNameProblem(name) ?: when {
                name == old -> null
                File(directory, "$name.txt").exists() && !name.equals(old, ignoreCase = true) -> "Макрос с таким названием уже есть."
                else -> null
            }
        }) { name ->
            if (name == old) return@askText
            if (modified && !save()) return@askText
            val target = File(directory, "$name.txt")
            if (!file.renameTo(target)) {
                context.info("Макросы", "Не удалось переименовать:\n${file.path}")
                return@askText
            }
            current = target
            reloadList(select = name)
        }
    }

    fun importMacro(name: String, text: String) {
        var base = name.trim().removeSuffix(".txt").removeSuffix(".TXT").trim()
        if (Storage.fileNameProblem(base) != null) base = base.replace(Regex("[\\\\/:*?\"<>|]"), "_").trimStart('.').trim()
        if (base.isEmpty()) base = "макрос"
        var free = base
        var n = 2
        while (File(directory, "$free.txt").exists()) free = "$base (${n++})"
        confirmDiscard {
            try {
                directory.mkdirs()
                File(directory, "$free.txt").writeText(text.removePrefix("﻿"), Charsets.UTF_8)
            } catch (e: IOException) {
                context.info("Импорт макроса", "Не удалось сохранить:\n${e.message}")
                return@confirmDiscard
            }
            current = null
            setModified(false)
            reloadList(select = free)
        }
    }

    /** Ask to save unsaved changes, then call [then] unless cancelled (Save / Discard / Cancel dialog). */
    fun confirmDiscard(then: () -> Unit) = confirmDiscard(then, {})

    private fun confirmDiscard(then: () -> Unit, otherwise: () -> Unit) {
        if (!modified) {
            then()
            return
        }
        AlertDialog.Builder(context)
            .setTitle("Несохранённые изменения")
            .setMessage("Сохранить изменения в «${current?.nameWithoutExtension ?: ""}»?")
            .setPositiveButton("Сохранить") { _, _ -> if (save()) then() else otherwise() }
            .setNeutralButton("Не сохранять") { _, _ ->
                setModified(false)
                then()
            }
            .setNegativeButton("Отмена") { _, _ -> otherwise() }
            .setOnCancelListener { otherwise() }
            .show()
    }

    private fun setModified(modified: Boolean) {
        this.modified = modified
        val name = current?.nameWithoutExtension ?: "нет макросов — нажмите «Новый»"
        title.text = name + if (modified) " *" else ""
        saveButton.isEnabled = modified
    }

    private fun showMenu(anchor: View) {
        val popup = PopupMenu(context, anchor)
        val idle = current != null && !running
        popup.menu.add(0, MENU_DELETE, 0, "Удалить").isEnabled = idle
        popup.menu.add(0, MENU_RENAME, 1, "Переименовать…").isEnabled = idle
        popup.menu.add(0, MENU_IMPORT, 2, "Импорт…").isEnabled = !running
        popup.menu.add(0, MENU_EXPORT, 3, "Экспорт…").isEnabled = current != null
        popup.menu.add(0, MENU_CHEAT, 4, if (cheat.visibility == View.VISIBLE) "Скрыть шпаргалку" else "Показать шпаргалку")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_DELETE -> deleteMacro()
                MENU_RENAME -> renameMacro()
                MENU_IMPORT -> onImportRequested()
                MENU_EXPORT -> current?.let { onExportRequested(it.name, editor.text.toString()) }
                MENU_CHEAT -> cheat.visibility = if (cheat.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
            true
        }
        popup.show()
    }

    // ------------------------------------------------------------------ validation

    private fun onTextChanged() {
        if (loading) return
        setModified(true)
        handler.removeCallbacks(validateLater)
        handler.postDelayed(validateLater, VALIDATE_DELAY_MS)
    }

    private fun validate(): Boolean {
        handler.removeCallbacks(validateLater)
        errorLine = null
        flat = emptyList()
        if (current == null) {
            status.text = ""
            updateHighlight()
            runButton.isEnabled = false
            return false
        }
        try {
            val steps = parseMacro(editor.text.toString()) { encodeCommand(profile, it) }
            flat = flatten(steps)
        } catch (e: MacroException) {
            errorLine = e.line
            status.text = "✗ ${e.message}"
            status.setTextColor(Palette.RED)
            updateHighlight()
            runButton.isEnabled = false
            return false
        }
        val seconds = totalDuration(flat)
        status.text = "✓ Шагов: ${flat.size}, длительность ≈ ${String.format(Locale.US, "%.1f", seconds)} с"
        status.setTextColor(Palette.GREEN)
        updateHighlight()
        runButton.isEnabled = !running && flat.isNotEmpty()
        return flat.isNotEmpty()
    }

    private fun updateHighlight() {
        val text = editor.text ?: return
        errorSpan?.let { text.removeSpan(it) }
        runSpan?.let { text.removeSpan(it) }
        errorSpan = null
        runSpan = null
        errorLine?.let { line ->
            lineRange(text, line)?.let { (start, end) ->
                errorSpan = BackgroundColorSpan(ERROR_LINE_COLOR).also { text.setSpan(it, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            }
        }
        runLine?.let { line ->
            lineRange(text, line)?.let { (start, end) ->
                runSpan = BackgroundColorSpan(RUN_LINE_COLOR).also { text.setSpan(it, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            }
        }
    }

    /** Start and end offsets of 1-based [line], including its line break when there is one. */
    private fun lineRange(text: CharSequence, line: Int): Pair<Int, Int>? {
        if (line < 1) return null
        var start = 0
        for (n in 1 until line) {
            val i = text.indexOf('\n', start)
            if (i < 0) return null
            start = i + 1
        }
        if (start > text.length) return null
        val newline = text.indexOf('\n', start)
        val end = if (newline < 0) text.length else newline + 1
        return if (end > start) start to end else null
    }

    // ------------------------------------------------------------------ running

    fun runCurrent() {
        val file = current ?: return
        if (running) return
        if (modified && !save()) return
        if (validate()) onRun(flat.toList(), file.nameWithoutExtension)
    }

    fun onStarted(name: String) {
        running = true
        setEditorReadOnly(true)
        runButton.isEnabled = false
        stopButton.isEnabled = true
        spinner.isEnabled = false
        newButton.isEnabled = false
        progress.max = 1
        progress.progress = 0
        progressLabel.text = ""
        stepLabel.setTextColor(Palette.GREY)
        stepLabel.text = "Макрос «$name» запущен"
    }

    fun onStep(index: Int, step: FlatStep) {
        runLine = step.line
        updateHighlight()
        lineRange(editor.text, step.line)?.let { (start, _) -> editor.bringPointIntoView(start) }
        stepLabel.setTextColor(Palette.GREY)
        stepLabel.text = "Шаг ${index + 1} из ${flat.size}: ${step.describe()}"
    }

    fun onProgress(elapsed: Double, total: Double) {
        progress.max = maxOf(1, (total * 10).toInt())
        progress.progress = (elapsed * 10).toInt()
        progressLabel.text = "${String.format(Locale.US, "%.1f", elapsed)} / ${String.format(Locale.US, "%.1f", total)} с"
    }

    fun onFinished(ok: Boolean, message: String) {
        running = false
        runLine = null
        setEditorReadOnly(false)
        stopButton.isEnabled = false
        spinner.isEnabled = true
        newButton.isEnabled = true
        updateHighlight()
        runButton.isEnabled = flat.isNotEmpty()
        stepLabel.text = "Макрос $message"
        stepLabel.setTextColor(if (ok) Palette.GREEN else Palette.RED)
        if (ok) progress.progress = progress.max
    }

    private fun setEditorReadOnly(readOnly: Boolean) {
        if (readOnly) {
            editor.keyListener = null // still scrollable and selectable, but not editable
        } else {
            editor.inputType = EDITOR_INPUT_TYPE // brings back a key listener for this input type
            editor.typeface = Typeface.MONOSPACE
            editor.setHorizontallyScrolling(false)
        }
    }
}
