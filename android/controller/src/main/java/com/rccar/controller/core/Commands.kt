package com.rccar.controller.core

/**
 * Text command lines <-> packet payloads (rc_controller/protocol/commands.py).
 *
 * One syntax is used everywhere: the terminal, drive templates in the profile, button commands
 * and `send` steps in macros:
 *
 *     SS_SA 50 -20        named command from the profile, arguments in order
 *     0x05 1 2            raw bytes: first one is CODE, the rest go out as-is
 *
 * Numbers may be decimal, hex (0x..) or binary (0b..).
 */
class CommandException(message: String) : IllegalArgumentException(message)

class EncodedCommand(
    val text: String,
    val name: String,
    val code: Int,
    val args: List<Long>,
    val payload: ByteArray,
    val spec: CommandSpec?,
)

/** One decoded field of a reply's DATA part. */
data class FieldValue(
    val spec: FieldSpec,
    val raw: Long,
    val text: String, // scaled, with unit
    val valid: Boolean? = null, // from the reply's validity mask; null if the field has no validity bit
)

class ReplyInfo(
    val ack: Int?,
    val ackText: String,
    val data: ByteArray,
    val values: List<FieldValue> = emptyList(),
    val note: String = "",
) {
    val ok: Boolean get() = ack == 0

    val fields: List<Pair<String, String>> get() = values.map { it.spec.name to it.text }

    fun summary(): String {
        if (ack == null) return "пустой ответ"
        val parts = mutableListOf("ACK $ack: $ackText")
        if (fields.isNotEmpty()) parts.add(fields.joinToString(" ") { "${it.first}=${it.second}" })
        else if (data.isNotEmpty()) parts.add("DATA [${hexBytes(data)}]")
        if (note.isNotEmpty()) parts.add(note)
        return parts.joinToString(" · ")
    }
}

fun parseIntToken(token: String): Long {
    val value = parsePythonInt(token, leadingZeros = true)
        ?: throw CommandException("«$token» — не число (пишите 10, -5, 0x1F или 0b101)")
    return value.toLongSaturated()
}

private fun toBytes(value: Long, size: Int, byteOrder: String): ByteArray {
    val little = ByteArray(size) { ((value shr (8 * it)) and 0xFF).toByte() }
    return if (byteOrder == "little") little else little.reversedArray()
}

fun encodeCommand(profile: Profile, text: String): EncodedCommand {
    val tokens = text.pySplit()
    if (tokens.isEmpty()) throw CommandException("пустая команда")
    val head = tokens[0]

    val encoded: EncodedCommand
    if (head[0].isDigit() || head[0] == '+' || head[0] == '-') {
        val values = tokens.map { parseIntToken(it) }
        for ((token, value) in tokens.zip(values)) {
            if (value !in -128..255) throw CommandException("«$token» не помещается в один байт (-128…255)")
        }
        val payload = ByteArray(values.size) { (values[it] and 0xFF).toByte() }
        val code = payload[0].toInt() and 0xFF
        val spec = profile.byCode(code)
        encoded = EncodedCommand(
            text = tokens.joinToString(" "),
            name = spec?.name ?: "0x${hexByte(code)}",
            code = code,
            args = values.drop(1),
            payload = payload,
            spec = spec,
        )
    } else {
        val spec = profile.find(head)
            ?: throw CommandException("неизвестная команда «$head» (список команд — в справке)")
        val args = tokens.drop(1)
        if (args.size != spec.params.size) {
            val n = spec.params.size
            val word = plural(n, "параметр", "параметра", "параметров")
            throw CommandException("${spec.name} ожидает $n $word: ${spec.signature}")
        }
        val values = mutableListOf<Long>()
        var payload = byteArrayOf(spec.code.toByte())
        for ((param, token) in spec.params.zip(args)) {
            val value = parseIntToken(token)
            if (value < param.min || value > param.max) {
                throw CommandException("${spec.name}: параметр ${param.name} = $value вне диапазона ${param.min}…${param.max}")
            }
            values.add(value)
            payload += toBytes(value, param.size, profile.byteOrder)
        }
        encoded = EncodedCommand(
            text = (listOf(spec.name) + values.map { it.toString() }).joinToString(" "),
            name = spec.name,
            code = spec.code,
            args = values,
            payload = payload,
            spec = spec,
        )
    }

    if (encoded.payload.size > profile.packet.maxPayload) {
        throw CommandException("слишком длинная команда: ${encoded.payload.size} байт, максимум ${profile.packet.maxPayload}")
    }
    return encoded
}

/** Python's `template.format_map(values)` for `{name}` fields (plus `{{`, `}}` and the `d` / `+d` specs). */
fun renderTemplate(template: String, values: Map<String, Long>): String {
    val out = StringBuilder()
    var i = 0
    fun bad(reason: String): Nothing = throw CommandException("ошибка в шаблоне «$template»: $reason")
    while (i < template.length) {
        val c = template[i]
        when {
            c == '{' && template.getOrNull(i + 1) == '{' -> {
                out.append('{')
                i += 2
            }
            c == '}' && template.getOrNull(i + 1) == '}' -> {
                out.append('}')
                i += 2
            }
            c == '}' -> bad("одиночная «}»")
            c == '{' -> {
                val end = template.indexOf('}', i + 1)
                if (end < 0) bad("нет закрывающей «}»")
                val field = template.substring(i + 1, end)
                val name = field.substringBefore(':')
                val spec = if (field.contains(':')) field.substringAfter(':') else ""
                val value = values[name] ?: run {
                    val known = values.keys.joinToString(", ") { "{$it}" }
                    throw CommandException("в шаблоне «$template» неизвестная переменная {$name}; есть: $known")
                }
                out.append(
                    when (spec) {
                        "", "d" -> value.toString()
                        "+d", "+" -> if (value >= 0) "+$value" else value.toString()
                        else -> bad("формат «$spec» не поддерживается")
                    }
                )
                i = end + 1
            }
            else -> {
                out.append(c)
                i++
            }
        }
    }
    return out.toString()
}

val DRIVE_VARIABLES = listOf("speed", "angle", "left", "right")

/** Fail at load time if a drive/stop/keepalive template or a button command cannot be encoded. */
fun checkProfileTemplates(profile: Profile) {
    val drive = profile.drive
    val checks = mutableListOf<Triple<String, String, List<Map<String, Long>>>>()
    val extremes = mutableListOf<Map<String, Long>>()
    for (s in listOf(-1L, 0L, 1L)) for (a in listOf(-1L, 0L, 1L)) {
        extremes.add(
            linkedMapOf(
                "speed" to s * drive.maxSpeed,
                "angle" to a * drive.maxAngle,
                "left" to s * drive.maxSpeed,
                "right" to a * drive.maxSpeed,
            )
        )
    }
    drive.command.forEachIndexed { i, t -> checks.add(Triple("drive.command[${i + 1}]", t, extremes)) }
    drive.stop.forEachIndexed { i, t -> checks.add(Triple("drive.stop[${i + 1}]", t, listOf(emptyMap()))) }
    drive.brake.forEachIndexed { i, t -> checks.add(Triple("drive.brake[${i + 1}]", t, listOf(emptyMap()))) }
    if (profile.link.keepaliveCommand.isNotEmpty()) {
        checks.add(Triple("link.keepalive_command", profile.link.keepaliveCommand, listOf(emptyMap())))
    }
    for ((where, template, variants) in checks) {
        for (values in variants) {
            try {
                encodeCommand(profile, renderTemplate(template, values))
            } catch (e: CommandException) {
                val detail = values.entries.joinToString(", ") { "${it.key}=${it.value}" }
                val suffix = if (detail.isNotEmpty()) " (при $detail)" else ""
                throw ProfileException("$where: ${e.message}$suffix")
            }
        }
    }
    // Button commands are sent as written, not rendered as templates.
    profile.buttons.forEachIndexed { i, button ->
        for (line in button.command) {
            try {
                encodeCommand(profile, line)
            } catch (e: CommandException) {
                throw ProfileException("button[${i + 1}].command: ${e.message}")
            }
        }
    }
}

fun decodeInt(data: ByteArray, offset: Int, size: Int, signed: Boolean, byteOrder: String): Long {
    var value = 0L
    for (k in 0 until size) {
        val index = if (byteOrder == "little") offset + size - 1 - k else offset + k
        value = (value shl 8) or (data[index].toLong() and 0xFF)
    }
    if (signed && size < 8) {
        val bits = size * 8
        if (value and (1L shl (bits - 1)) != 0L) value -= 1L shl bits
    }
    return value
}

private fun formatField(spec: FieldSpec, raw: Long): String {
    val scale = spec.scale ?: return "$raw${spec.unit}"
    return formatG(raw * scale, 4) + spec.unit
}

/** Human-readable form of a command payload (for the log). */
fun describePayload(profile: Profile, payload: ByteArray): String {
    if (payload.isEmpty()) return "(пусто)"
    val code = payload[0].toInt() and 0xFF
    val spec = profile.byCode(code)
    if (spec == null) {
        val rest = if (payload.size > 1) " [${hexBytes(payload.copyOfRange(1, payload.size))}]" else ""
        return "0x${hexByte(code)}$rest"
    }
    val expected = 1 + spec.params.sumOf { it.size }
    if (payload.size != expected) {
        return "${spec.name}? [${hexBytes(payload.copyOfRange(1, payload.size))}] (ожидалось $expected байт, пришло ${payload.size})"
    }
    val parts = mutableListOf(spec.name)
    var offset = 1
    for (param in spec.params) {
        parts.add("${param.name}=${decodeInt(payload, offset, param.size, param.signed, profile.byteOrder)}")
        offset += param.size
    }
    return parts.joinToString(" ")
}

/** Decode ACK + DATA, using the reply layout of the command it answers. */
fun decodeReply(profile: Profile, request: CommandSpec?, payload: ByteArray): ReplyInfo {
    if (payload.isEmpty()) return ReplyInfo(ack = null, ackText = "", data = ByteArray(0))
    val ack = payload[0].toInt() and 0xFF
    val data = payload.copyOfRange(1, payload.size)
    val raws = mutableListOf<Pair<FieldSpec, Long>>()
    var note = ""
    if (request != null && request.reply.isNotEmpty() && data.isNotEmpty()) {
        var offset = 0
        for (spec in request.reply) {
            if (offset + spec.size > data.size) {
                note = "данных меньше, чем описано в профиле"
                break
            }
            raws.add(spec to decodeInt(data, offset, spec.size, spec.signed, profile.byteOrder))
            offset += spec.size
        }
        if (offset < data.size && note.isEmpty()) {
            note = "ещё ${data.size - offset} байт: ${hexBytes(data.copyOfRange(offset, data.size))}"
        }
    }
    val mask = raws.firstOrNull { it.first.validMask }?.second
    val values = raws.map { (spec, raw) ->
        val bit = spec.validBit
        FieldValue(spec, raw, formatField(spec, raw), if (bit == null || mask == null) null else (mask shr bit) and 1L == 1L)
    }
    return ReplyInfo(ack = ack, ackText = profile.ackText(ack), data = data, values = values, note = note)
}
