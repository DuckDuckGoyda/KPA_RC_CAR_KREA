package com.rccar.controller.ui

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView

/** Colours of the PC program (rc_controller/gui/widgets.py). */
object Palette {
    const val GREY = 0xFF9E9E9E.toInt()
    const val YELLOW = 0xFFF9A825.toInt()
    const val GREEN = 0xFF2E7D32.toInt()
    const val RED = 0xFFC62828.toInt()
    const val RED_DARK = 0xFF8E1B1B.toInt()
    const val BLUE = 0xFF1565C0.toInt()
    const val PURPLE = 0xFF5E35B1.toInt()
    const val TEAL = 0xFF00897B.toInt()
    const val ORANGE = 0xFFE65100.toInt()
    const val TEXT = 0xFF212121.toInt()
    const val MID = 0xFFBDBDBD.toInt()
    const val PANEL = 0xFFF5F5F5.toInt()
    const val ERROR_ROW = 0xFFFDE0E0.toInt()
    const val ECHO_ROW = 0xFFFFF3C4.toInt()
}

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun Context.dp(value: Number): Int = (value.toFloat() * resources.displayMetrics.density + 0.5f).toInt()

fun Context.label(text: CharSequence = "", sizeSp: Float = 14f, color: Int = Palette.TEXT, bold: Boolean = false): TextView =
    TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

fun Context.hint(text: CharSequence): TextView = label(text, 13f, Palette.GREY)

fun Context.button(text: CharSequence, onClick: () -> Unit): Button = Button(this).apply {
    this.text = text
    isAllCaps = false
    minWidth = 0
    minimumWidth = 0
    setPadding(dp(12), paddingTop, dp(12), paddingBottom)
    setOnClickListener { onClick() }
}

/**
 * Runs [action] the moment a finger lands, not when it lifts: a stop button must not wait for the
 * release, nor be lost when the finger slides off it. Clicks from accessibility services and
 * keyboards still go through the click listener.
 */
@SuppressLint("ClickableViewAccessibility")
fun View.onPress(action: () -> Unit) {
    setOnClickListener { action() }
    setOnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                view.isPressed = true
                action()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.isPressed = false
        }
        true // handled here, so the release does not click a second time
    }
}

fun Context.checkBox(text: CharSequence, checked: Boolean = false, onChange: (Boolean) -> Unit = {}): CheckBox =
    CheckBox(this).apply {
        this.text = text
        isChecked = checked
        setOnCheckedChangeListener { _, on -> onChange(on) }
    }

fun Context.editText(hintText: CharSequence = "", mono: Boolean = false, singleLine: Boolean = true): EditText =
    EditText(this).apply {
        hint = hintText
        if (mono) typeface = Typeface.MONOSPACE
        if (singleLine) {
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS // no autocorrect
        }
    }

fun Context.numberEdit(value: Int): EditText = EditText(this).apply {
    inputType = InputType.TYPE_CLASS_NUMBER
    setText(value.toString())
    isSingleLine = true
    gravity = Gravity.END
    minEms = 4
}

fun EditText.intValue(default: Int, lo: Int, hi: Int): Int = (text.toString().trim().toIntOrNull() ?: default).coerceIn(lo, hi)

fun EditText.onTextChanged(action: (String) -> Unit) {
    addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) = action(s?.toString().orEmpty())
    })
}

fun Context.spinner(items: List<String>, selected: Int = 0, onSelect: (Int) -> Unit = {}): Spinner = Spinner(this).apply {
    setItems(items)
    if (selected in items.indices) setSelection(selected, false)
    onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = onSelect(position)
        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }
}

fun Spinner.setItems(items: List<String>) {
    adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, items).also {
        it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
    }
}

fun Context.vertical(padding: Int = 0): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(padding, padding, padding, padding)
}

fun Context.horizontal(padding: Int = 0): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    setPadding(padding, padding, padding, padding)
}

/** Add [view] with the given size; returns the view for chaining. */
fun <V : View> LinearLayout.add(
    view: V,
    width: Int = if (orientation == LinearLayout.VERTICAL) MATCH else WRAP,
    height: Int = WRAP,
    weight: Float = 0f,
    gravity: Int = -1,
    margin: Int = 0,
): V {
    val lp = LinearLayout.LayoutParams(width, height, weight)
    if (gravity != -1) lp.gravity = gravity
    lp.setMargins(margin, margin, margin, margin)
    addView(view, lp)
    return view
}

fun View.detach() {
    (parent as? ViewGroup)?.removeView(this)
}

fun rounded(color: Int, radius: Float, stroke: Int = 0, strokeColor: Int = 0): GradientDrawable = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radius
    if (stroke > 0) setStroke(stroke, strokeColor)
}

fun Context.section(title: String): TextView = label(title, 15f, Palette.BLUE, bold = true).apply {
    setPadding(0, dp(10), 0, dp(4))
}

fun Context.info(title: String, message: CharSequence) {
    AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("OK", null).show()
}

fun Context.confirm(title: String, message: CharSequence, yes: String = "Да", action: () -> Unit) {
    AlertDialog.Builder(this).setTitle(title).setMessage(message)
        .setPositiveButton(yes) { _, _ -> action() }
        .setNegativeButton("Отмена", null)
        .show()
}

/** Like QInputDialog.getText; [check] returns an error text or null. */
fun Context.askText(title: String, prompt: String, initial: String = "", check: (String) -> String? = { null }, done: (String) -> Unit) {
    val edit = editText().apply { setText(initial); setSelection(initial.length) }
    val error = label("", 13f, Palette.RED)
    val box = vertical(dp(20)).apply {
        add(hint(prompt))
        add(edit)
        add(error)
    }
    val dialog = AlertDialog.Builder(this).setTitle(title).setView(box)
        .setPositiveButton("OK", null)
        .setNegativeButton("Отмена", null)
        .create()
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val text = edit.text.toString().trim()
            val problem = check(text)
            if (problem != null) {
                error.text = problem
            } else {
                dialog.dismiss()
                done(text)
            }
        }
    }
    dialog.show()
}
