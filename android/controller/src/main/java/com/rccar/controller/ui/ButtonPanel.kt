package com.rccar.controller.ui

import android.app.AlertDialog
import android.content.Context
import android.text.Html
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import com.rccar.controller.core.ButtonSpec
import com.rccar.controller.core.KeyCombo
import com.rccar.controller.core.Keys
import com.rccar.controller.core.Profile
import com.rccar.controller.core.encodeCommand

private const val MIN_COLUMNS = 3
private const val MAX_LABEL = 14
private const val FLASH_MS = 150L

fun splitCommands(text: String): List<String> = text.split(";").map { it.trim() }.filter { it.isNotEmpty() }

/** Keys with the same name everywhere (Qt's portable text, as in core/Keys.kt). */
private val KEY_NAMES: Map<Int, String> = buildMap {
    for (i in 0 until 26) put(KeyEvent.KEYCODE_A + i, ('A' + i).toString())
    for (i in 0..9) put(KeyEvent.KEYCODE_0 + i, ('0' + i).toString())
    for (i in 0 until 12) put(KeyEvent.KEYCODE_F1 + i, "F${i + 1}")
    put(KeyEvent.KEYCODE_SPACE, "Space")
    put(KeyEvent.KEYCODE_ESCAPE, "Esc")
    put(KeyEvent.KEYCODE_TAB, "Tab")
    put(KeyEvent.KEYCODE_DEL, "Backspace")
    put(KeyEvent.KEYCODE_ENTER, "Return")
    put(KeyEvent.KEYCODE_INSERT, "Ins")
    put(KeyEvent.KEYCODE_FORWARD_DEL, "Del")
    put(KeyEvent.KEYCODE_MOVE_HOME, "Home")
    put(KeyEvent.KEYCODE_MOVE_END, "End")
    put(KeyEvent.KEYCODE_PAGE_UP, "PgUp")
    put(KeyEvent.KEYCODE_PAGE_DOWN, "PgDown")
    put(KeyEvent.KEYCODE_DPAD_LEFT, "Left")
    put(KeyEvent.KEYCODE_DPAD_UP, "Up")
    put(KeyEvent.KEYCODE_DPAD_RIGHT, "Right")
    put(KeyEvent.KEYCODE_DPAD_DOWN, "Down")
    put(KeyEvent.KEYCODE_BREAK, "Pause")
    put(KeyEvent.KEYCODE_SYSRQ, "Print")
    put(KeyEvent.KEYCODE_MENU, "Menu")
    put(KeyEvent.KEYCODE_MINUS, "-")
    put(KeyEvent.KEYCODE_EQUALS, "=")
    put(KeyEvent.KEYCODE_LEFT_BRACKET, "[")
    put(KeyEvent.KEYCODE_RIGHT_BRACKET, "]")
    put(KeyEvent.KEYCODE_SEMICOLON, ";")
    put(KeyEvent.KEYCODE_APOSTROPHE, "'")
    put(KeyEvent.KEYCODE_COMMA, ",")
    put(KeyEvent.KEYCODE_PERIOD, ".")
    put(KeyEvent.KEYCODE_SLASH, "/")
    put(KeyEvent.KEYCODE_BACKSLASH, "\\")
    put(KeyEvent.KEYCODE_GRAVE, "`")
    put(KeyEvent.KEYCODE_PLUS, "+")
    put(KeyEvent.KEYCODE_STAR, "*")
}

/** Numeric keypad keys: the same names with the Num modifier, like Qt's KeypadModifier. */
private val KEYPAD_NAMES: Map<Int, String> = buildMap {
    for (i in 0..9) put(KeyEvent.KEYCODE_NUMPAD_0 + i, ('0' + i).toString())
    put(KeyEvent.KEYCODE_NUMPAD_ADD, "+")
    put(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, "-")
    put(KeyEvent.KEYCODE_NUMPAD_MULTIPLY, "*")
    put(KeyEvent.KEYCODE_NUMPAD_DIVIDE, "/")
    put(KeyEvent.KEYCODE_NUMPAD_DOT, ".")
    put(KeyEvent.KEYCODE_NUMPAD_COMMA, ",")
    put(KeyEvent.KEYCODE_NUMPAD_EQUALS, "=")
    put(KeyEvent.KEYCODE_NUMPAD_ENTER, "Enter")
}

/** A hardware key press as a [KeyCombo]; null for modifier-only and unknown keys. */
fun keyComboFor(event: KeyEvent): KeyCombo? {
    val code = event.keyCode
    var mods = 0
    if (event.isCtrlPressed) mods = mods or KeyCombo.CTRL
    if (event.isAltPressed) mods = mods or KeyCombo.ALT
    if (event.isShiftPressed) mods = mods or KeyCombo.SHIFT
    if (event.isMetaPressed) mods = mods or KeyCombo.META
    KEYPAD_NAMES[code]?.let { return KeyCombo(it, mods or KeyCombo.KEYPAD) }
    return KEY_NAMES[code]?.let { KeyCombo(it, mods) }
}

/** "W", "1", "F2", "Space", "Num+1", "Ctrl+L", "Up"… (Keys.text order: Ctrl, Alt, Shift, Meta, Num). */
fun keyNameFor(event: KeyEvent): String? = keyComboFor(event)?.let { Keys.text(it) }

/** True for key events typed on a phone's on-screen keyboard rather than a real one. */
fun isSoftKeyboard(event: KeyEvent): Boolean =
    (event.flags and KeyEvent.FLAG_SOFT_KEYBOARD) != 0 || event.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD

/** Button pad: user-defined buttons that send protocol commands, each optionally on a key (button_panel.py). */
class ButtonPanel(context: Context, profile: Profile) : LinearLayout(context) {
    var onTrigger: (Int) -> Unit = {}
    var onChange: (List<ButtonSpec>) -> Unit = {}

    private var profile: Profile = profile
    private var columns = MIN_COLUMNS
    private val padButtons = mutableListOf<Button>()
    private val grid = context.vertical()
    private val emptyLabel = context.hint("Кнопок пока нет. «Добавить» — вывести любую команду протокола на кнопку.")

    private val buttons: List<ButtonSpec> get() = profile.buttons

    init {
        orientation = VERTICAL
        val pad = context.dp(6)
        val inner = context.vertical(pad)
        inner.add(grid)
        inner.add(emptyLabel)
        inner.add(context.button("＋ Добавить") { addButton() }, WRAP, margin = context.dp(2))
        inner.add(context.hint("Долгое нажатие на кнопку — изменить, переставить, удалить."))
        val scroll = ScrollView(context)
        scroll.addView(inner, LayoutParams(MATCH, WRAP))
        add(scroll, MATCH, 0, 1f)
        setProfile(profile)
    }

    fun setProfile(profile: Profile) {
        this.profile = profile
        rebuild()
    }

    fun flash(index: Int) {
        val button = padButtons.getOrNull(index) ?: return
        button.isPressed = true
        button.postDelayed({ button.isPressed = false }, FLASH_MS)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val wanted = maxOf(MIN_COLUMNS, w / context.dp(120))
        if (wanted != columns) {
            columns = wanted
            post { rebuild() } // not in the middle of a layout pass
        }
    }

    private fun rebuild() {
        grid.removeAllViews()
        padButtons.clear()
        var row: LinearLayout? = null
        buttons.forEachIndexed { index, spec ->
            if (index % columns == 0) row = grid.add(context.horizontal())
            val button = padButton(spec, index)
            row!!.add(button, 0, WRAP, 1f, margin = context.dp(2))
            padButtons.add(button)
        }
        val left = if (buttons.isEmpty()) 0 else (columns - buttons.size % columns) % columns
        repeat(left) { row?.add(View(context), 0, 1, 1f, margin = context.dp(2)) }
        emptyLabel.visibility = if (buttons.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun padButton(spec: ButtonSpec, index: Int): Button {
        val title = if (spec.title.length <= MAX_LABEL) spec.title else spec.title.take(MAX_LABEL - 1) + "…"
        return Button(context).apply {
            text = title
            isAllCaps = false
            minHeight = context.dp(52)
            minimumHeight = context.dp(52)
            isFocusable = false
            var tip = spec.command.joinToString("\n")
            if (spec.label.isNotEmpty()) tip = "${spec.label}\n$tip"
            tooltipText = tip
            setOnClickListener { onTrigger(index) }
            setOnLongClickListener { menu(index, it); true }
        }
    }

    // ------------------------------------------------------------------ editing

    private fun menu(index: Int, anchor: View) {
        val popup = PopupMenu(context, anchor)
        val m = popup.menu
        m.add(0, 1, 0, "Изменить…")
        m.add(0, 2, 1, "Переместить назад").isEnabled = index > 0
        m.add(0, 3, 2, "Переместить вперёд").isEnabled = index < buttons.size - 1
        m.add(0, 4, 3, "Удалить")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> edit(index)
                2 -> move(index, -1)
                3 -> move(index, 1)
                4 -> delete(index)
            }
            true
        }
        popup.show()
    }

    private fun addButton() {
        ButtonDialog(context, profile, null) { spec -> onChange(buttons + spec) }.show()
    }

    private fun edit(index: Int) {
        val list = buttons.toMutableList()
        if (index !in list.indices) return
        ButtonDialog(context, profile, list[index]) { spec ->
            if (spec != list[index]) {
                list[index] = spec
                onChange(list)
            }
        }.show()
    }

    private fun move(index: Int, delta: Int) {
        val list = buttons.toMutableList()
        val target = index + delta
        if (index in list.indices && target in list.indices) {
            val tmp = list[index]
            list[index] = list[target]
            list[target] = tmp
            onChange(list)
        }
    }

    private fun delete(index: Int) {
        val spec = buttons.getOrNull(index) ?: return
        context.confirm("Удалить кнопку", "Удалить кнопку «${spec.title}»?", "Удалить") {
            onChange(buttons.filterIndexed { i, _ -> i != index })
        }
    }
}

/**
 * Add / edit one button (ButtonDialog in button_panel.py), without the key field: on the phone a
 * button is tapped. A key set on the PC (the profile is shared) is kept as it is.
 */
private class ButtonDialog(
    private val context: Context,
    private val profile: Profile,
    initial: ButtonSpec?,
    private val done: (ButtonSpec) -> Unit,
) {
    private val key = initial?.key ?: ""
    private val labelEdit: EditText = context.editText("необязательно — по умолчанию сама команда").apply {
        setText(initial?.label ?: "")
    }
    private val commandEdit = AutoCompleteTextView(context).apply {
        isSingleLine = true
        threshold = 1
        hint = "LED 0"
        typeface = android.graphics.Typeface.MONOSPACE
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setAdapter(ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, profile.commands.map { it.name }))
        setText(initial?.command?.joinToString("; ") ?: "")
    }
    private val error: TextView = context.label("", 13f, Palette.RED)
    private val dialog: AlertDialog
    private var saveButton: Button? = null

    init {
        val box = context.vertical(context.dp(20))
        box.add(context.label("Надпись:"))
        box.add(labelEdit)
        box.add(context.label("Команда:"))
        box.add(commandEdit)
        box.add(
            context.hint(
                Html.fromHtml(
                    "Команда — как в терминале: <tt>LED 0</tt>, <tt>SS_SA 50 0</tt>, <tt>0x05 1 2</tt>. " +
                        "Несколько команд — через <tt>;</tt>.",
                    Html.FROM_HTML_MODE_LEGACY,
                )
            ),
            margin = 0,
        ).apply { setPadding(0, context.dp(8), 0, context.dp(4)) }
        box.add(error)
        val scroll = ScrollView(context)
        scroll.addView(box)

        dialog = AlertDialog.Builder(context)
            .setTitle(if (initial != null) "Изменить кнопку" else "Новая кнопка")
            .setView(scroll)
            .setPositiveButton("Сохранить", null)
            .setNegativeButton("Отмена", null)
            .create()
        dialog.setOnShowListener {
            val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            saveButton = save
            save.setOnClickListener {
                if (problem().isEmpty()) {
                    dialog.dismiss()
                    done(current())
                }
            }
            validate()
        }
        for (edit in listOf(labelEdit, commandEdit)) edit.onTextChanged { validate() }
    }

    fun show() = dialog.show()

    private fun current() = ButtonSpec(
        command = splitCommands(commandEdit.text.toString()),
        label = labelEdit.text.toString().trim(),
        key = key,
    )

    private fun problem(): String {
        val spec = current()
        if (spec.command.isEmpty()) return "Введите команду."
        for (line in spec.command) {
            try {
                encodeCommand(profile, line)
            } catch (e: IllegalArgumentException) {
                return "Команда «$line»: ${e.message}."
            }
        }
        return ""
    }

    private fun validate() {
        val problem = problem()
        error.text = problem
        error.visibility = if (problem.isEmpty()) View.GONE else View.VISIBLE
        saveButton?.isEnabled = problem.isEmpty()
    }
}
