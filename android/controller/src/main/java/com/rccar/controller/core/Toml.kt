package com.rccar.controller.core

/**
 * A TOML 1.0 reader for profile files (Python's tomllib on the PC side).
 *
 * Values come back as: String, Long, Double, Boolean, List<Any?> and LinkedHashMap<String, Any?>
 * (key order is kept). Dates and times are not needed by profiles and are reported as an error.
 * Error messages are in Russian and name the line and column.
 */
class TomlException(message: String, val line: Int, val column: Int) :
    IllegalArgumentException("строка $line, столбец $column: $message")

object Toml {
    fun parse(text: String): LinkedHashMap<String, Any?> = Parser(text.removePrefix("﻿")).parseDocument()

    private class Parser(private val s: String) {
        private var pos = 0
        private val root = LinkedHashMap<String, Any?>()

        // Tables that may not be reopened or extended, and arrays that [[header]] may append to.
        private val explicitTables = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        private val dottedTables = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        private val frozen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        private val tableArrays = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())

        fun parseDocument(): LinkedHashMap<String, Any?> {
            var current = root
            while (true) {
                skipWhitespace()
                if (pos >= s.length) break
                val c = s[pos]
                when {
                    c == '#' -> skipComment()
                    c == '\n' -> pos++
                    c == '\r' -> expectNewline()
                    c == '[' -> {
                        current = if (peek(1) == '[') parseArrayTableHeader() else parseTableHeader()
                        endOfLine()
                    }
                    else -> {
                        parseKeyValue(current, inline = false)
                        endOfLine()
                    }
                }
            }
            return root
        }

        // ------------------------------------------------------------------ headers

        private fun parseTableHeader(): LinkedHashMap<String, Any?> {
            pos++ // [
            skipWhitespace()
            val keys = parseKey()
            skipWhitespace()
            expect(']', "ожидалась «]» в конце заголовка таблицы")
            var table = root
            for ((i, key) in keys.withIndex()) {
                val existing = table[key]
                val last = i == keys.size - 1
                table = when {
                    existing == null -> LinkedHashMap<String, Any?>().also { table[key] = it }
                    existing is LinkedHashMap<*, *> -> {
                        @Suppress("UNCHECKED_CAST")
                        val t = existing as LinkedHashMap<String, Any?>
                        if (t in frozen) fail("таблица «${keys.take(i + 1).joinToString(".")}» уже задана целиком")
                        if (last && (t in explicitTables || t in dottedTables)) {
                            fail("таблица [${keys.joinToString(".")}] задана дважды")
                        }
                        t
                    }
                    existing is MutableList<*> && existing in tableArrays && !last -> {
                        @Suppress("UNCHECKED_CAST")
                        existing.last() as LinkedHashMap<String, Any?>
                    }
                    else -> fail("ключ «${keys.take(i + 1).joinToString(".")}» уже задан и не является таблицей")
                }
            }
            explicitTables.add(table)
            return table
        }

        private fun parseArrayTableHeader(): LinkedHashMap<String, Any?> {
            pos += 2 // [[
            skipWhitespace()
            val keys = parseKey()
            skipWhitespace()
            if (!(peek(0) == ']' && peek(1) == ']')) fail("ожидалось «]]» в конце заголовка массива таблиц")
            pos += 2
            var table = root
            for ((i, key) in keys.withIndex()) {
                val existing = table[key]
                val last = i == keys.size - 1
                if (last) {
                    val list: MutableList<Any?> = when {
                        existing == null -> ArrayList<Any?>().also { table[key] = it; tableArrays.add(it) }
                        existing is MutableList<*> && existing in tableArrays -> {
                            @Suppress("UNCHECKED_CAST")
                            existing as MutableList<Any?>
                        }
                        else -> fail("ключ «${keys.joinToString(".")}» уже задан и не является массивом таблиц")
                    }
                    val fresh = LinkedHashMap<String, Any?>()
                    list.add(fresh)
                    explicitTables.add(fresh)
                    return fresh
                }
                table = when {
                    existing == null -> LinkedHashMap<String, Any?>().also { table[key] = it }
                    existing is LinkedHashMap<*, *> -> {
                        if (existing in frozen) fail("таблица «${keys.take(i + 1).joinToString(".")}» уже задана целиком")
                        @Suppress("UNCHECKED_CAST")
                        existing as LinkedHashMap<String, Any?>
                    }
                    existing is MutableList<*> && existing in tableArrays -> {
                        @Suppress("UNCHECKED_CAST")
                        existing.last() as LinkedHashMap<String, Any?>
                    }
                    else -> fail("ключ «${keys.take(i + 1).joinToString(".")}» уже задан и не является таблицей")
                }
            }
            error("unreachable")
        }

        // ------------------------------------------------------------------ key = value

        private fun parseKeyValue(target: LinkedHashMap<String, Any?>, inline: Boolean) {
            val keyStart = pos
            val keys = parseKey()
            skipWhitespace()
            if (peek(0) != '=') fail("ожидался знак «=» после ключа «${keys.joinToString(".")}»")
            pos++
            skipWhitespace()
            val value = parseValue()
            var table = target
            for ((i, key) in keys.dropLast(1).withIndex()) {
                val existing = table[key]
                table = when {
                    existing == null -> LinkedHashMap<String, Any?>().also {
                        table[key] = it
                        dottedTables.add(it)
                    }
                    existing is LinkedHashMap<*, *> && existing !in frozen && (existing in dottedTables || inline) &&
                        existing !in explicitTables -> {
                        @Suppress("UNCHECKED_CAST")
                        existing as LinkedHashMap<String, Any?>
                    }
                    else -> failAt(keyStart, "ключ «${keys.take(i + 1).joinToString(".")}» уже задан")
                }
            }
            val last = keys.last()
            if (table.containsKey(last)) failAt(keyStart, "ключ «${keys.joinToString(".")}» задан дважды")
            table[last] = value
        }

        private fun parseKey(): List<String> {
            val parts = mutableListOf<String>()
            while (true) {
                skipWhitespace()
                val c = peek(0)
                parts += when {
                    c == '"' -> {
                        if (peek(1) == '"' && peek(2) == '"') fail("многострочная строка не может быть ключом")
                        parseBasicString()
                    }
                    c == '\'' -> {
                        if (peek(1) == '\'' && peek(2) == '\'') fail("многострочная строка не может быть ключом")
                        parseLiteralString()
                    }
                    c != null && isBareKeyChar(c) -> {
                        val start = pos
                        while (pos < s.length && isBareKeyChar(s[pos])) pos++
                        s.substring(start, pos)
                    }
                    else -> fail("ожидался ключ")
                }
                skipWhitespace()
                if (peek(0) == '.') {
                    pos++
                    continue
                }
                return parts
            }
        }

        private fun isBareKeyChar(c: Char) = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '_' || c == '-'

        // ------------------------------------------------------------------ values

        private fun parseValue(): Any? {
            val c = peek(0) ?: fail("ожидалось значение")
            return when (c) {
                '"' -> if (peek(1) == '"' && peek(2) == '"') parseMultilineBasic() else parseBasicString()
                '\'' -> if (peek(1) == '\'' && peek(2) == '\'') parseMultilineLiteral() else parseLiteralString()
                '[' -> parseArray()
                '{' -> parseInlineTable()
                else -> parseScalar()
            }
        }

        private fun parseArray(): List<Any?> {
            pos++ // [
            val items = ArrayList<Any?>()
            while (true) {
                skipBlank()
                if (peek(0) == ']') {
                    pos++
                    return items
                }
                items.add(parseValue())
                skipBlank()
                when (peek(0)) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return items
                    }
                    null -> fail("массив не закрыт: нет «]»")
                    else -> fail("ожидалась «,» или «]» в массиве")
                }
            }
        }

        private fun parseInlineTable(): LinkedHashMap<String, Any?> {
            pos++ // {
            val table = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek(0) == '}') {
                pos++
                frozen.add(table)
                return table
            }
            while (true) {
                skipWhitespace()
                if (peek(0) == '\n' || peek(0) == '\r') fail("внутри { … } нельзя переносить строку")
                parseKeyValue(table, inline = true)
                skipWhitespace()
                when (peek(0)) {
                    ',' -> {
                        pos++
                        skipWhitespace()
                        if (peek(0) == '}') fail("после последнего значения в { … } запятая не нужна")
                    }
                    '}' -> {
                        pos++
                        freezeDeep(table)
                        return table
                    }
                    null -> fail("таблица не закрыта: нет «}»")
                    '\n', '\r' -> fail("внутри { … } нельзя переносить строку")
                    else -> fail("ожидалась «,» или «}»")
                }
            }
        }

        private fun freezeDeep(table: LinkedHashMap<String, Any?>) {
            frozen.add(table)
            for (value in table.values) if (value is LinkedHashMap<*, *>) {
                @Suppress("UNCHECKED_CAST")
                freezeDeep(value as LinkedHashMap<String, Any?>)
            }
        }

        private val intDec = Regex("[+-]?(0|[1-9](_?[0-9])*)")
        private val intHex = Regex("0x[0-9A-Fa-f](_?[0-9A-Fa-f])*")
        private val intOct = Regex("0o[0-7](_?[0-7])*")
        private val intBin = Regex("0b[01](_?[01])*")
        private val float = Regex("[+-]?(0|[1-9](_?[0-9])*)(\\.[0-9](_?[0-9])*)?([eE][+-]?[0-9](_?[0-9])*)?")
        private val dateLike = Regex("\\d{4}-\\d{2}-\\d{2}.*|\\d{2}:\\d{2}.*")

        private fun parseScalar(): Any {
            val start = pos
            while (pos < s.length && (s[pos].isLetterOrDigit() || s[pos] in "_+-.:")) pos++
            val token = s.substring(start, pos)
            if (token.isEmpty()) failAt(start, "ожидалось значение (число, строка в кавычках, true/false, [ … ] или { … })")
            return when {
                token == "true" -> true
                token == "false" -> false
                token in listOf("inf", "+inf") -> Double.POSITIVE_INFINITY
                token == "-inf" -> Double.NEGATIVE_INFINITY
                token in listOf("nan", "+nan", "-nan") -> Double.NaN
                intDec.matches(token) -> integer(token.replace("_", ""), 10, start)
                intHex.matches(token) -> integer(token.substring(2).replace("_", ""), 16, start)
                intOct.matches(token) -> integer(token.substring(2).replace("_", ""), 8, start)
                intBin.matches(token) -> integer(token.substring(2).replace("_", ""), 2, start)
                float.matches(token) && (token.contains('.') || token.contains('e') || token.contains('E')) ->
                    token.replace("_", "").toDouble()
                dateLike.matches(token) -> failAt(start, "даты и время в профиле не поддерживаются")
                token.firstOrNull()?.isLetter() == true ->
                    failAt(start, "«$token» — строку нужно взять в кавычки: \"$token\"")
                else -> failAt(start, "«$token» — неверное значение")
            }
        }

        private fun integer(digits: String, radix: Int, start: Int): Long {
            val value = java.math.BigInteger(digits, radix)
            if (value.bitLength() > 63) failAt(start, "число слишком большое")
            return value.toLong()
        }

        private fun parseBasicString(): String {
            pos++ // "
            val out = StringBuilder()
            while (true) {
                val c = peek(0) ?: fail("строка не закрыта: нет кавычки")
                when {
                    c == '"' -> {
                        pos++
                        return out.toString()
                    }
                    c == '\\' -> out.append(parseEscape())
                    c == '\n' || c == '\r' -> fail("строка не закрыта: нет кавычки до конца строки")
                    isControl(c) -> fail("управляющий символ в строке")
                    else -> {
                        out.append(c)
                        pos++
                    }
                }
            }
        }

        private fun parseMultilineBasic(): String {
            pos += 3
            if (peek(0) == '\n') pos++ else if (peek(0) == '\r' && peek(1) == '\n') pos += 2
            val out = StringBuilder()
            while (true) {
                val c = peek(0) ?: fail("многострочная строка не закрыта: нет \"\"\"")
                when {
                    c == '"' && peek(1) == '"' && peek(2) == '"' -> {
                        // Up to two quotes may directly precede the closing delimiter.
                        var quotes = 3
                        while (quotes < 5 && peek(quotes) == '"') quotes++
                        out.append("\"".repeat(quotes - 3))
                        pos += quotes
                        return out.toString()
                    }
                    c == '\\' && lineEndingBackslash() -> {
                        pos++
                        while (pos < s.length && (s[pos] == ' ' || s[pos] == '\t' || s[pos] == '\n' || s[pos] == '\r')) pos++
                    }
                    c == '\\' -> out.append(parseEscape())
                    c == '\r' && peek(1) == '\n' -> {
                        out.append('\n')
                        pos += 2
                    }
                    c != '\n' && isControl(c) -> fail("управляющий символ в строке")
                    else -> {
                        out.append(c)
                        pos++
                    }
                }
            }
        }

        private fun lineEndingBackslash(): Boolean {
            var i = pos + 1
            while (i < s.length && (s[i] == ' ' || s[i] == '\t')) i++
            return i < s.length && (s[i] == '\n' || s[i] == '\r')
        }

        private fun parseEscape(): String {
            pos++ // backslash
            val c = peek(0) ?: fail("строка оборвалась после «\\»")
            pos++
            return when (c) {
                'b' -> "\b"
                't' -> "\t"
                'n' -> "\n"
                'f' -> "\u000C"
                'r' -> "\r"
                '"' -> "\""
                '\\' -> "\\"
                'u' -> unicodeEscape(4)
                'U' -> unicodeEscape(8)
                else -> failAt(pos - 2, "неизвестная escape-последовательность «\\$c»")
            }
        }

        private fun unicodeEscape(n: Int): String {
            if (pos + n > s.length) fail("неполная escape-последовательность \\u")
            val hex = s.substring(pos, pos + n)
            val code = hex.toIntOrNull(16) ?: fail("«$hex» — не шестнадцатеричное число")
            if (code > 0x10FFFF || code in 0xD800..0xDFFF) fail("недопустимый символ U+$hex")
            pos += n
            return String(Character.toChars(code))
        }

        private fun parseLiteralString(): String {
            pos++ // '
            val start = pos
            while (true) {
                val c = peek(0) ?: fail("строка не закрыта: нет апострофа")
                if (c == '\'') {
                    pos++
                    return s.substring(start, pos - 1)
                }
                if (c == '\n' || c == '\r') fail("строка не закрыта: нет апострофа до конца строки")
                if (isControl(c)) fail("управляющий символ в строке")
                pos++
            }
        }

        private fun parseMultilineLiteral(): String {
            pos += 3
            if (peek(0) == '\n') pos++ else if (peek(0) == '\r' && peek(1) == '\n') pos += 2
            val out = StringBuilder()
            while (true) {
                val c = peek(0) ?: fail("многострочная строка не закрыта: нет '''")
                if (c == '\'' && peek(1) == '\'' && peek(2) == '\'') {
                    var quotes = 3
                    while (quotes < 5 && peek(quotes) == '\'') quotes++
                    out.append("'".repeat(quotes - 3))
                    pos += quotes
                    return out.toString()
                }
                if (c == '\r' && peek(1) == '\n') {
                    out.append('\n')
                    pos += 2
                    continue
                }
                if (c != '\n' && isControl(c)) fail("управляющий символ в строке")
                out.append(c)
                pos++
            }
        }

        private fun isControl(c: Char) = (c < ' ' && c != '\t') || c == '\u007F'

        // ------------------------------------------------------------------ whitespace

        private fun peek(offset: Int): Char? = s.getOrNull(pos + offset)

        private fun skipWhitespace() {
            while (pos < s.length && (s[pos] == ' ' || s[pos] == '\t')) pos++
        }

        private fun skipComment() {
            while (pos < s.length && s[pos] != '\n' && s[pos] != '\r') {
                if (isControl(s[pos])) fail("управляющий символ в комментарии")
                pos++
            }
        }

        /** Whitespace, newlines and comments (inside arrays). */
        private fun skipBlank() {
            while (pos < s.length) {
                when (s[pos]) {
                    ' ', '\t', '\n' -> pos++
                    '\r' -> expectNewline()
                    '#' -> skipComment()
                    else -> return
                }
            }
        }

        private fun expectNewline() {
            if (peek(0) == '\r' && peek(1) == '\n') pos += 2
            else if (peek(0) == '\n') pos++
            else fail("одиночный символ CR")
        }

        private fun endOfLine() {
            skipWhitespace()
            if (peek(0) == '#') skipComment()
            when (peek(0)) {
                null -> {}
                '\n', '\r' -> expectNewline()
                else -> fail("после значения в той же строке может быть только комментарий (#)")
            }
        }

        private fun expect(c: Char, message: String) {
            if (peek(0) != c) fail(message)
            pos++
        }

        private fun fail(message: String): Nothing = failAt(pos, message)

        private fun failAt(at: Int, message: String): Nothing {
            var line = 1
            var col = 1
            for (i in 0 until minOf(at, s.length)) {
                if (s[i] == '\n') {
                    line++
                    col = 1
                } else {
                    col++
                }
            }
            throw TomlException(message, line, col)
        }
    }
}
