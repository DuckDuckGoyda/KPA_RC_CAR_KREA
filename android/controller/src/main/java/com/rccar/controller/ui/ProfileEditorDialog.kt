package com.rccar.controller.ui

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import com.rccar.controller.core.ProfileException
import com.rccar.controller.core.ProfileWriter
import java.io.File
import java.io.IOException

/** [check] returns an error text or null; on successful save the file is written (ProfileWriter.writeAtomically) and [onSaved] runs. */
fun showProfileEditor(context: Context, file: File, check: (String) -> String?, onSaved: () -> Unit) {
    val original = try {
        file.readText(Charsets.UTF_8).removePrefix("﻿")
    } catch (e: IOException) {
        context.info("Профиль", "Не удалось открыть файл ${file.name}:\n${e.message}")
        return
    }
    var saved = original

    val dialog = Dialog(context, android.R.style.Theme_Material_Light_NoActionBar)
    val editor = EditText(context).apply {
        typeface = Typeface.MONOSPACE
        textSize = 13f
        gravity = Gravity.TOP or Gravity.START
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        isSingleLine = false
        setHorizontallyScrolling(false)
        setText(original)
    }
    val status = context.label("", 13f)

    fun showStatus(problem: String?) {
        if (problem == null) {
            status.text = "✓ Профиль в порядке"
            status.setTextColor(Palette.GREEN)
        } else {
            status.text = "✗ $problem"
            status.setTextColor(Palette.RED)
        }
    }

    fun save(): Boolean {
        val text = editor.text.toString()
        val problem = check(text)
        showStatus(problem)
        if (problem != null) return false
        try {
            ProfileWriter.writeAtomically(file, text.toByteArray(Charsets.UTF_8))
        } catch (e: ProfileException) { // writeAtomically reports I/O errors this way
            context.info("Профиль", "Не удалось сохранить ${file.name}:\n${e.message}")
            return false
        } catch (e: IOException) {
            context.info("Профиль", "Не удалось сохранить ${file.name}:\n${e.message}")
            return false
        }
        saved = text
        status.text = "✓ Сохранено"
        onSaved()
        return true
    }

    fun close() {
        if (editor.text.toString() == saved) {
            dialog.dismiss()
            return
        }
        AlertDialog.Builder(context)
            .setTitle("Несохранённые изменения")
            .setMessage("Сохранить изменения в ${file.name}?")
            .setPositiveButton("Сохранить") { _, _ -> if (save()) dialog.dismiss() }
            .setNegativeButton("Не сохранять") { _, _ -> dialog.dismiss() }
            .setNeutralButton("Отмена", null)
            .show()
    }

    val top = context.horizontal(context.dp(4))
    top.setBackgroundColor(Palette.PANEL)
    top.add(context.label("Профиль: ${file.name}", 16f, bold = true), 0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    top.add(context.button("Закрыть") { close() })

    val buttons = context.horizontal(context.dp(4))
    buttons.add(context.button("Проверить") { showStatus(check(editor.text.toString())) })
    buttons.add(context.button("Сохранить") { save() })

    val root = context.vertical()
    root.add(top)
    root.add(editor, MATCH, 0, 1f)
    root.add(status.apply { setPadding(context.dp(8), 0, context.dp(8), 0) })
    root.add(buttons)
    dialog.setContentView(root, ViewGroup.LayoutParams(MATCH, MATCH))
    dialog.setCancelable(false) // Back goes through close(), which asks about unsaved changes
    dialog.setOnKeyListener { _, keyCode, event ->
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) {
            close()
            true
        } else {
            keyCode == android.view.KeyEvent.KEYCODE_BACK
        }
    }
    if (android.os.Build.VERSION.SDK_INT >= 33) {
        // Predictive back (targetSdk 33+) doesn't send KEYCODE_BACK, so ask about unsaved changes here too.
        dialog.onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { close() }
    }
    @Suppress("DEPRECATION") // still what resizes the dialog for the keyboard before Android 11
    dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    dialog.show()
    root.setOnApplyWindowInsetsListener { v, insets ->
        @Suppress("DEPRECATION")
        v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
        insets
    }
    root.requestApplyInsets()
}
