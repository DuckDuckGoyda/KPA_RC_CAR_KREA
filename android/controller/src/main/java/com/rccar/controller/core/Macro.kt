package com.rccar.controller.core

/**
 * Macro language (rc_controller/control/macro.py): a plain-text list of driving steps.
 *
 *     # Туда и обратно
 *     вперёд 1.5 скорость=80
 *     тормоз 0.5
 *     назад 1.5 скорость=60 угол=-30
 *     повтор 2
 *         команда LED 0
 *         пауза 0.3
 *         команда LED 1
 *     конец
 *
 * English keywords work too (forward, backward, stop, brake, wait, send, text, hex, speed,
 * repeat, end). Speed and angle are percentages of the profile's maximum; the speed-limit
 * slider scales them further.
 */
const val DEFAULT_SPEED = 50.0 // %
const val DEFAULT_BRAKE_S = 0.5
const val MAX_REPEAT = 1000
const val MAX_FLAT_STEPS = 100_000

private val KEYWORDS: Map<String, String> = buildMap {
    val table = mapOf(
        "forward" to listOf("forward", "вперед", "вперёд"),
        "backward" to listOf("backward", "back", "назад"),
        "stop" to listOf("stop", "стоп"),
        "brake" to listOf("brake", "тормоз"),
        "wait" to listOf("wait", "пауза", "ждать"),
        "send" to listOf("send", "команда", "отправить"),
        "text" to listOf("text", "текст"),
        "hex" to listOf("hex"),
        "speed" to listOf("speed", "скорость"),
        "repeat" to listOf("repeat", "повтор", "повторить"),
        "end" to listOf("end", "конец"),
    )
    for ((canonical, aliases) in table) for (alias in aliases) put(alias, canonical)
}

private val OPTIONS = mapOf("speed" to "speed", "скорость" to "speed", "angle" to "angle", "угол" to "angle")

private val DURATION = Regex("^(\\d+(?:[.,]\\d+)?)(s|с|сек|ms|мс)?$", RegexOption.IGNORE_CASE)
private val NUMBER = Regex("^[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?$")

class MacroException(val line: Int, val detail: String) : IllegalArgumentException("строка $line: $detail")

sealed class MacroStep {
    abstract val line: Int
}

/** A step that the runner executes; repeat blocks are flattened away before running. */
sealed class FlatStep : MacroStep() {
    abstract fun describe(): String
}

data class DriveStep(
    override val line: Int,
    val action: String, // forward | backward | stop | brake
    val duration: Double,
    val speed: Double = 0.0, // 0..1 of max speed
    val angle: Double = 0.0, // -1..1 of max angle
) : FlatStep() {
    override fun describe(): String {
        val names = mapOf("forward" to "вперёд", "backward" to "назад", "stop" to "стоп", "brake" to "тормоз")
        var text = "${names.getValue(action)} ${formatG(duration)} с"
        if (action == "forward" || action == "backward") {
            text += ", скорость ${formatG(speed * 100)} %"
            if (angle != 0.0) text += ", угол ${formatG(angle * 100)} %"
        }
        return text
    }
}

data class WaitStep(override val line: Int, val duration: Double) : FlatStep() {
    override fun describe() = "пауза ${formatG(duration)} с"
}

data class SendStep(override val line: Int, val command: String) : FlatStep() {
    override fun describe() = "команда $command"
}

class RawStep(override val line: Int, val data: ByteArray, val display: String) : FlatStep() {
    override fun describe() = "данные $display"
}

data class RepeatBlock(override val line: Int, val count: Int, val body: List<MacroStep>) : MacroStep()

fun parseDuration(token: String, line: Int): Double {
    val match = DURATION.matchEntire(token.trim())
        ?: throw MacroException(line, "«$token» — не длительность (пример: 1.5, 1.5с, 500мс)")
    val value = match.groupValues[1].replace(",", ".").toDouble()
    val unit = match.groupValues[2].ifEmpty { "s" }.lowercase()
    return if (unit == "ms" || unit == "мс") value / 1000 else value
}

private fun parsePercent(token: String, line: Int, name: String, lo: Double, hi: Double): Double {
    val text = token.trim().trimEnd('%').replace(",", ".")
    if (!NUMBER.matches(text)) throw MacroException(line, "$name: «$token» — не число")
    val value = text.toDouble()
    if (value < lo || value > hi) throw MacroException(line, "$name: допустимо от ${formatG(lo)} до ${formatG(hi)} %")
    return value
}

/** Turn `AT\r\n` style escapes into bytes; other characters are UTF-8. */
fun decodeEscapes(text: String): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val simple = mapOf('r' to 13, 'n' to 10, 't' to 9, '0' to 0, '\\' to 92, '"' to 34, '\'' to 39)
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        if (ch == '\\' && i + 1 < text.length) {
            val next = text[i + 1]
            val code = simple[next]
            if (code != null) {
                out.write(code)
                i += 2
                continue
            }
            if (next == 'x' && i + 4 <= text.length && text.substring(i + 2, i + 4).all { it in "0123456789abcdefABCDEF" }) {
                out.write(text.substring(i + 2, i + 4).toInt(16))
                i += 4
                continue
            }
        }
        // Keep surrogate pairs together so emoji survive.
        val end = if (Character.isHighSurrogate(ch) && i + 1 < text.length) i + 2 else i + 1
        out.write(text.substring(i, end).toByteArray(Charsets.UTF_8))
        i = end
    }
    return out.toByteArray()
}

/**
 * Python's shlex in POSIX mode with whitespace_split, '#' comments and no escape character:
 * quotes group words and are removed, backslashes are kept for [decodeEscapes].
 */
fun tokenizeMacroLine(lineText: String, line: Int): List<String> {
    val tokens = mutableListOf<String>()
    val token = StringBuilder()
    var inToken = false
    var quote: Char? = null
    var i = 0
    while (i < lineText.length) {
        val c = lineText[i]
        val q = quote
        if (q != null) {
            if (c == q) quote = null else token.append(c)
        } else if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
            if (inToken) {
                tokens.add(token.toString())
                token.clear()
                inToken = false
            }
        } else if (c == '#') {
            break
        } else if (c == '"' || c == '\'') {
            quote = c
            inToken = true
        } else {
            token.append(c)
            inToken = true
        }
        i++
    }
    if (quote != null) throw MacroException(line, "не закрыта кавычка")
    if (inToken) tokens.add(token.toString())
    return tokens
}

/** Parse macro text. [validateCommand] throws IllegalArgumentException on a bad `send` line. */
fun parseMacro(text: String, validateCommand: ((String) -> Unit)? = null): List<MacroStep> {
    val root = mutableListOf<MacroStep>()
    val stack = ArrayDeque<Triple<Int, Int, MutableList<MacroStep>>>() // (line, count, parent body)
    var body = root
    var defaultSpeed = DEFAULT_SPEED

    for ((index, rawLine) in ProfileWriter.splitLinesKeepEnds(text).withIndex()) {
        val number = index + 1
        val tokens = tokenizeMacroLine(rawLine.trimEnd('\n', '\r'), number)
        if (tokens.isEmpty()) continue
        val head = tokens[0].lowercase()
        val keyword = KEYWORDS[head] ?: throw MacroException(number, "неизвестное действие «${tokens[0]}»")
        val args = tokens.drop(1)

        when (keyword) {
            "forward", "backward" -> {
                if (args.isEmpty()) {
                    throw MacroException(number, "${tokens[0]}: укажите длительность, например «${tokens[0]} 1.5»")
                }
                val duration = parseDuration(args[0], number)
                var speed = defaultSpeed
                var angle = 0.0
                for (option in args.drop(1)) {
                    val key = option.substringBefore('=')
                    val value = if (option.contains('=')) option.substringAfter('=') else ""
                    val name = OPTIONS[key.lowercase()]
                    if (value.isEmpty() || name == null) throw MacroException(number, "«$option» — ожидалось скорость=… или угол=…")
                    if (name == "speed") speed = parsePercent(value, number, "скорость", 0.0, 100.0)
                    else angle = parsePercent(value, number, "угол", -100.0, 100.0)
                }
                body.add(DriveStep(number, keyword, duration, speed / 100, angle / 100))
            }
            "stop", "brake" -> {
                if (args.size > 1) throw MacroException(number, "${tokens[0]}: лишние параметры")
                val default = if (keyword == "brake") DEFAULT_BRAKE_S else 0.0
                val duration = if (args.isNotEmpty()) parseDuration(args[0], number) else default
                body.add(DriveStep(number, keyword, duration))
            }
            "wait" -> {
                if (args.size != 1) throw MacroException(number, "${tokens[0]}: укажите одну длительность")
                body.add(WaitStep(number, parseDuration(args[0], number)))
            }
            "speed" -> {
                if (args.size != 1) throw MacroException(number, "${tokens[0]}: укажите скорость в процентах")
                defaultSpeed = parsePercent(args[0], number, "скорость", 0.0, 100.0)
            }
            "send" -> {
                if (args.isEmpty()) throw MacroException(number, "${tokens[0]}: укажите команду, например «${tokens[0]} LED 0»")
                val command = args.joinToString(" ")
                if (validateCommand != null) {
                    try {
                        validateCommand(command)
                    } catch (e: IllegalArgumentException) {
                        throw MacroException(number, e.message ?: "ошибка в команде")
                    }
                }
                body.add(SendStep(number, command))
            }
            "text" -> {
                if (args.size != 1) {
                    throw MacroException(number, "текст: возьмите строку в кавычки, например текст \"AT\\r\\n\"")
                }
                body.add(RawStep(number, decodeEscapes(args[0]), "\"${args[0]}\""))
            }
            "hex" -> {
                val joined = args.joinToString("")
                val ok = joined.length % 2 == 0 && joined.all { it in "0123456789abcdefABCDEF" }
                if (!ok) throw MacroException(number, "hex: ожидались байты вида AC 53 04")
                val data = ByteArray(joined.length / 2) { joined.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                if (data.isEmpty()) throw MacroException(number, "hex: нет данных")
                body.add(RawStep(number, data, hexBytes(data)))
            }
            "repeat" -> {
                if (args.size != 1 || args[0].isEmpty() || !args[0].all { it.isDigit() }) {
                    throw MacroException(number, "${tokens[0]}: укажите число повторов, например «${tokens[0]} 3»")
                }
                val count = args[0].toBigInteger()
                if (count < java.math.BigInteger.ONE || count > MAX_REPEAT.toBigInteger()) {
                    throw MacroException(number, "число повторов должно быть от 1 до $MAX_REPEAT")
                }
                stack.addLast(Triple(number, count.toInt(), body))
                body = mutableListOf()
            }
            "end" -> {
                if (args.isNotEmpty()) throw MacroException(number, "${tokens[0]}: лишние параметры")
                if (stack.isEmpty()) throw MacroException(number, "«${tokens[0]}» без «повтор»")
                val (start, count, parent) = stack.removeLast()
                parent.add(RepeatBlock(start, count, body.toList()))
                body = parent
            }
        }
    }
    if (stack.isNotEmpty()) throw MacroException(stack.last().first, "«повтор» не закрыт словом «конец»")
    return root.toList()
}

fun flatten(steps: List<MacroStep>): List<FlatStep> {
    val out = mutableListOf<FlatStep>()
    fun walk(items: List<MacroStep>) {
        for (step in items) {
            when (step) {
                is RepeatBlock -> repeat(step.count) { walk(step.body) }
                is FlatStep -> {
                    out.add(step)
                    if (out.size > MAX_FLAT_STEPS) {
                        throw MacroException(step.line, "макрос слишком длинный (больше $MAX_FLAT_STEPS шагов)")
                    }
                }
            }
        }
    }
    walk(steps)
    return out
}

fun totalDuration(steps: List<FlatStep>): Double = steps.sumOf {
    when (it) {
        is DriveStep -> it.duration
        is WaitStep -> it.duration
        else -> 0.0
    }
}

/** Template for a new macro file. */
const val NEW_MACRO_TEMPLATE = """# Новый макрос. Скорость и угол — в процентах от максимума.
вперёд 1.5 скорость=60
тормоз
назад 1.5 скорость=60
"""
