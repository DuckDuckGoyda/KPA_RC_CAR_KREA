package com.rccar.controller.core

import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.math.RoundingMode
import java.util.Locale

/** Small text helpers that behave like the Python originals (numbers, hex, plurals). */

fun hexBytes(data: ByteArray): String =
    data.joinToString(" ") { "%02X".format(Locale.US, it.toInt() and 0xFF) }

fun hexByte(value: Int): String = "%02X".format(Locale.US, value and 0xFF)

/** "1.5" style decimal with a fixed number of places; never uses the phone's decimal comma. */
fun fixed(value: Double, places: Int): String = "%.${places}f".format(Locale.US, value)

/**
 * Python's general format (`f"{x:.4g}"`): [precision] significant digits, trailing zeros removed,
 * scientific notation only for very large or small numbers.
 */
fun formatG(value: Double, precision: Int = 6): String {
    if (value.isNaN()) return "nan"
    if (value.isInfinite()) return if (value > 0) "inf" else "-inf"
    val p = if (precision == 0) 1 else precision
    if (value == 0.0) return if (1.0 / value < 0) "-0" else "0"
    val rounded = BigDecimal(value).round(MathContext(p, RoundingMode.HALF_EVEN))
    val exp = rounded.precision() - rounded.scale() - 1
    if (exp >= -4 && exp < p) {
        val plain = rounded.setScale(maxOf(0, p - 1 - exp), RoundingMode.HALF_EVEN).toPlainString()
        return stripFraction(plain)
    }
    val digits = rounded.unscaledValue().abs().toString().trimEnd('0').ifEmpty { "0" }
    val mantissa = if (digits.length > 1) digits[0] + "." + digits.substring(1) else digits
    val sign = if (rounded.signum() < 0) "-" else ""
    val expSign = if (exp < 0) "-" else "+"
    return "$sign${mantissa}e$expSign${"%02d".format(Locale.US, kotlin.math.abs(exp))}"
}

private fun stripFraction(text: String): String {
    if (!text.contains('.')) return text
    return text.trimEnd('0').trimEnd('.')
}

/** Russian plural form: 1 параметр, 2 параметра, 5 параметров. */
fun plural(n: Int, one: String, few: String, many: String): String {
    if (n % 10 == 1 && n % 100 != 11) return one
    if (n % 10 in 2..4 && n % 100 !in 12..14) return few
    return many
}

private val DIGITS = mapOf(16 to "0123456789abcdef", 10 to "0123456789", 8 to "01234567", 2 to "01")

/**
 * Python's `int(token, 0)`: decimal, 0x.., 0o.., 0b.., an optional sign and `_` between digits.
 * With [leadingZeros] = true a decimal like "007" is accepted too (Python's fallback to base 10).
 * Returns null if the text is not a number.
 */
fun parsePythonInt(token: String, leadingZeros: Boolean = true): BigInteger? {
    var text = token.trim()
    if (text.isEmpty()) return null
    var negative = false
    if (text[0] == '+' || text[0] == '-') {
        negative = text[0] == '-'
        text = text.substring(1)
    }
    var base = 10
    if (text.length >= 2 && text[0] == '0' && text[1].lowercaseChar() in "xob") {
        base = when (text[1].lowercaseChar()) {
            'x' -> 16
            'o' -> 8
            else -> 2
        }
        text = text.substring(2)
        if (text.startsWith("_")) text = text.substring(1) // "0x_1F" is allowed
    }
    if (text.isEmpty() || text.startsWith("_") || text.endsWith("_") || text.contains("__")) return null
    val digits = text.replace("_", "")
    val allowed = DIGITS.getValue(base)
    if (!digits.all { it.lowercaseChar() in allowed }) return null
    if (base == 10 && !leadingZeros && digits.length > 1 && digits[0] == '0' && digits.any { it != '0' }) return null
    val value = BigInteger(digits, base)
    return if (negative) value.negate() else value
}

/** [parsePythonInt] squeezed into a Long (huge values saturate, which every range check rejects). */
fun BigInteger.toLongSaturated(): Long = when {
    this > BigInteger.valueOf(Long.MAX_VALUE) -> Long.MAX_VALUE
    this < BigInteger.valueOf(Long.MIN_VALUE) -> Long.MIN_VALUE
    else -> this.toLong()
}

/** Splits on whitespace like Python's `str.split()`. */
fun String.pySplit(): List<String> = trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

/** "AC 53 04", "ac5304", "0xAC, 0x53" -> bytes; null if not whole hex bytes. */
fun parseHexBytes(text: String): ByteArray? {
    val clean = text.replace(",", " ").replace("0x", "").replace("0X", "").filter { !it.isWhitespace() }
    if (clean.length % 2 != 0) return null
    if (!clean.all { it in "0123456789abcdefABCDEF" }) return null
    return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

fun ByteArray.startsWith(prefix: ByteArray): Boolean =
    size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
