package com.rccar.controller.core

import java.io.File
import java.io.IOException

/**
 * Saving the button pad back into a profile file (rc_controller/protocol/profile_writer.py).
 *
 * Profiles are hand-edited and full of comments, so the file is never re-serialised as a whole.
 * Only the `[[button]]` blocks are replaced: the new blocks go where the first old one was (or at
 * the end of the file), and everything else, comments included, stays byte for byte. The result
 * is parsed again before it is written, and refused if anything but the buttons changed.
 */
object ProfileWriter {
    private val HEADER = Regex("""^\s*\[(\[)?\s*([A-Za-z0-9_.\-"' ]+?)\s*](])?\s*(#.*)?$""")

    /** A string literal the way Python's json.dumps(ensure_ascii=False) writes it (valid TOML too). */
    fun tomlString(value: String): String {
        val out = StringBuilder("\"")
        for (c in value) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (c < ' ') out.append("\\u%04x".format(c.code)) else out.append(c)
            }
        }
        return out.append('"').toString()
    }

    fun renderButtons(buttons: List<ButtonSpec>, newline: String = "\n"): String {
        val blocks = buttons.map { button ->
            val lines = mutableListOf("[[button]]")
            if (button.label.isNotEmpty()) lines.add("label = ${tomlString(button.label)}")
            if (button.command.size == 1) lines.add("command = ${tomlString(button.command[0])}")
            else lines.add("command = [${button.command.joinToString(", ") { tomlString(it) }}]")
            if (button.key.isNotEmpty()) lines.add("key = ${tomlString(button.key)}")
            lines.joinToString(newline) + newline
        }
        return blocks.joinToString(newline)
    }

    private fun isBlank(line: String) = line.isBlank()

    /** Lines with their line endings kept, like Python's splitlines(keepends=True). */
    fun splitLinesKeepEnds(text: String): MutableList<String> {
        val lines = mutableListOf<String>()
        var start = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\n' || c == '\r') {
                val end = if (c == '\r' && text.getOrNull(i + 1) == '\n') i + 2 else i + 1
                lines.add(text.substring(start, end))
                start = end
                i = end
            } else {
                i++
            }
        }
        if (start < text.length) lines.add(text.substring(start))
        return lines
    }

    private fun stripEol(line: String) = line.trimEnd('\n', '\r')

    /**
     * (start, end) line ranges of the [[button]] tables, end exclusive. A block runs to the next table
     * header, minus the comments and blank lines right before that header (they introduce the next
     * section), plus the blank lines that follow the block itself.
     */
    private fun buttonBlocks(lines: List<String>): List<Pair<Int, Int>> {
        val headers = lines.indices.filter { HEADER.matches(stripEol(lines[it])) }
        val blocks = mutableListOf<Pair<Int, Int>>()
        for ((n, start) in headers.withIndex()) {
            val match = HEADER.matchEntire(stripEol(lines[start]))!!
            val isArray = match.groups[1] != null && match.groups[3] != null
            if (!(isArray && match.groupValues[2] == "button")) continue
            var end = if (n + 1 < headers.size) headers[n + 1] else lines.size
            while (end > start + 1 && (isBlank(lines[end - 1]) || lines[end - 1].trimStart().startsWith("#"))) end--
            while (end < lines.size && isBlank(lines[end])) end++
            blocks.add(start to end)
        }
        return blocks
    }

    fun replaceButtons(text: String, buttons: List<ButtonSpec>): String {
        val newline = if (text.contains("\r\n")) "\r\n" else "\n"
        val lines = splitLinesKeepEnds(text)
        val rendered = renderButtons(buttons, newline)
        val blocks = buttonBlocks(lines)

        if (blocks.isEmpty()) {
            if (rendered.isEmpty()) return text
            if (lines.isNotEmpty() && !(lines.last().endsWith("\n") || lines.last().endsWith("\r"))) {
                lines[lines.size - 1] = lines.last() + newline
            }
            if (lines.isNotEmpty() && !isBlank(lines.last())) lines.add(newline)
            return lines.joinToString("") + rendered
        }

        val removed = blocks.flatMap { (start, end) -> (start until end).toList() }.toSet()
        val out = mutableListOf<String>()
        var insertAt: Int? = null
        for ((i, line) in lines.withIndex()) {
            if (i in removed) {
                if (insertAt == null && rendered.isNotEmpty()) {
                    out.add(rendered)
                    insertAt = out.size
                }
                continue
            }
            out.add(line)
        }
        // Keep a blank line between the buttons and whatever section follows them.
        val at = insertAt
        if (at != null && at < out.size && !isBlank(out[at])) out.add(at, newline)
        return out.joinToString("")
    }

    /** Replace the profile's buttons on disk. Throws ProfileException and leaves the file alone on any problem. */
    fun saveButtons(file: File, buttons: List<ButtonSpec>) {
        val raw = try {
            file.readBytes()
        } catch (e: IOException) {
            throw ProfileException("не удалось прочитать файл ${file.path}: ${e.message}")
        }
        val bom = raw.size >= 3 && raw[0] == 0xEF.toByte() && raw[1] == 0xBB.toByte() && raw[2] == 0xBF.toByte()
        val text = String(raw, Charsets.UTF_8).removePrefix("﻿")

        val old = try {
            parseProfileText(text, source = file.path)
        } catch (e: ProfileException) {
            throw ProfileException("файл профиля сейчас с ошибкой, кнопки не сохранены: ${e.message}")
        }
        val newText = replaceButtons(text, buttons)
        val new = parseProfileText(newText, source = file.path)
        if (new.buttons != buttons || new.copy(buttons = emptyList()) != old.copy(buttons = emptyList())) {
            throw ProfileException(
                "не удалось аккуратно записать кнопки в этот файл профиля — " +
                    "добавьте их вручную блоками [[button]] (см. справку, раздел «Профиль»)"
            )
        }
        writeAtomically(file, (if (bom) byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) else ByteArray(0)) + newText.toByteArray(Charsets.UTF_8))
    }

    fun writeAtomically(file: File, bytes: ByteArray) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        try {
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                file.writeBytes(bytes)
                tmp.delete()
            }
        } catch (e: IOException) {
            tmp.delete()
            throw ProfileException("не удалось записать файл ${file.path}: ${e.message}")
        }
    }
}
