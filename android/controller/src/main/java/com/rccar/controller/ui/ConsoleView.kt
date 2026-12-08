package com.rccar.controller.ui

import android.content.Context
import android.graphics.Typeface
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.widget.ScrollView
import android.widget.TextView

/** Scrolling monospace text that keeps to the bottom while the user hasn't scrolled away. */
class ConsoleView(context: Context, private val maxChars: Int = 150_000) : ScrollView(context) {
    private val text = TextView(context)
    private var stick = true

    init {
        text.typeface = Typeface.MONOSPACE
        text.textSize = 12f
        text.setTextColor(Palette.TEXT)
        text.setTextIsSelectable(true)
        text.setText("", TextView.BufferType.EDITABLE)
        val pad = context.dp(4)
        text.setPadding(pad, pad, pad, pad)
        addView(text, LayoutParams(MATCH, WRAP))
        isFillViewport = true
        text.viewTreeObserver.addOnGlobalLayoutListener { if (stick) scrollTo(0, maxOf(0, text.height - height)) }
    }

    val isEmpty: Boolean get() = text.length() == 0

    var hint: CharSequence
        get() = text.hint ?: ""
        set(value) {
            text.hint = value
        }

    // Follow new text only while the reader is at the bottom; scrolling up stops that until they come back.
    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        stick = t + height >= text.height - context.dp(32)
    }

    fun append(s: CharSequence, color: Int? = null) {
        val buffer = text.editableText ?: return
        val start = buffer.length
        buffer.append(s)
        if (color != null) buffer.setSpan(ForegroundColorSpan(color), start, buffer.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (buffer.length > maxChars) {
            val from = buffer.length - maxChars * 2 / 3
            val cut = buffer.indexOf('\n', from).let { if (it < 0) from else it + 1 }
            buffer.delete(0, cut)
        }
    }

    fun clear() {
        text.editableText?.clear()
        stick = true
    }
}
