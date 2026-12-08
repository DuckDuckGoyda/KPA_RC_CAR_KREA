package com.rccar.controller.core

/**
 * Protocol profile: everything car-specific, loaded from one TOML file (rc_controller/protocol/profile.py).
 *
 * The code never hard-codes command names or codes; it only reads them from here, so the command
 * set can change with the firmware. Validation errors are in Russian because teammates edit these files.
 */
open class ProfileException(message: String) : IllegalArgumentException(message)

val PARAM_TYPES: Map<String, Pair<Int, Boolean>> = linkedMapOf(
    "int8" to (1 to true),
    "uint8" to (1 to false),
    "int16" to (2 to true),
    "uint16" to (2 to false),
    "int32" to (4 to true),
    "uint32" to (4 to false),
)

val DRIVE_MODES = listOf("speed_angle", "differential")
val GAMEPAD_STICKS = listOf("left_stick", "right_stick")
val GAMEPAD_THROTTLES = listOf("auto", "triggers") + GAMEPAD_STICKS
val GAMEPAD_BUTTONS = listOf("A", "B", "X", "Y", "LB", "RB", "BACK", "START")

fun typeRange(typeName: String): Pair<Long, Long> {
    val (size, signed) = PARAM_TYPES.getValue(typeName)
    val bits = size * 8
    return if (signed) -(1L shl (bits - 1)) to (1L shl (bits - 1)) - 1 else 0L to (1L shl bits) - 1
}

data class ParamSpec(val name: String, val type: String, val min: Long, val max: Long, val description: String = "") {
    val size: Int get() = PARAM_TYPES.getValue(type).first
    val signed: Boolean get() = PARAM_TYPES.getValue(type).second
}

/** One field of a reply's DATA part. */
data class FieldSpec(
    val name: String,
    val type: String,
    val description: String = "",
    val scale: Double? = null,
    val unit: String = "",
    val validBit: Int? = null, // bit in the reply's validity mask that says this field is trustworthy
    val validMask: Boolean = false, // this field is the validity mask itself
) {
    val size: Int get() = PARAM_TYPES.getValue(type).first
    val signed: Boolean get() = PARAM_TYPES.getValue(type).second
}

data class CommandSpec(
    val name: String,
    val code: Int,
    val params: List<ParamSpec> = emptyList(),
    val description: String = "",
    val reply: List<FieldSpec> = emptyList(),
) {
    val signature: String get() = (listOf(name) + params.map { "<${it.name}>" }).joinToString(" ")
}

data class LinkSettings(
    val baudrate: Int = 19200,
    val waitForReply: Boolean = true,
    val replyTimeoutMs: Int = 200,
    val retries: Int = 3,
    val retryIntervalMs: Int = 1000,
    val lostAfterFailures: Int = 3,
    val keepaliveCommand: String = "",
    val keepalivePeriodMs: Int = 1000,
    val keepaliveEnabled: Boolean = true,
    val frameTimeoutMs: Int = 100,
)

data class DriveSettings(
    val mode: String = "speed_angle",
    val command: List<String> = emptyList(),
    val stop: List<String> = emptyList(),
    val brake: List<String> = emptyList(),
    val maxSpeed: Long = 127,
    val maxAngle: Long = 127,
    val invertSpeed: Boolean = false,
    val invertAngle: Boolean = false,
    val resendMs: Int = 200,
    val minIntervalMs: Int = 100,
    val accel: Double = 2.0,
    val decel: Double = 3.0,
    val steerRate: Double = 5.0,
    val centerRate: Double = 8.0,
)

data class KeySettings(
    val forward: String = "W",
    val backward: String = "S",
    val left: String = "A",
    val right: String = "D",
    val stop: String = "Space",
) {
    fun asMap(): LinkedHashMap<String, String> =
        linkedMapOf("forward" to forward, "backward" to backward, "left" to left, "right" to right, "stop" to stop)
}

data class GamepadSettings(
    val enabled: Boolean = true,
    val throttle: String = "auto",
    val steering: String = "left_stick",
    val deadzone: Double = 0.15,
    val stopButton: String = "B",
)

/** One button of the button pad: command lines to send, optionally on a key. */
data class ButtonSpec(val command: List<String>, val label: String = "", val key: String = "") {
    val title: String get() = label.ifEmpty { command.joinToString("; ") }
}

data class Profile(
    val name: String,
    val description: String = "",
    val source: String = "",
    val packet: PacketFormat = PacketFormat(),
    val byteOrder: String = "little",
    val acks: Map<Int, String> = emptyMap(),
    val commands: List<CommandSpec> = emptyList(),
    val link: LinkSettings = LinkSettings(),
    val drive: DriveSettings = DriveSettings(),
    val keys: KeySettings = KeySettings(),
    val gamepad: GamepadSettings = GamepadSettings(),
    val buttons: List<ButtonSpec> = emptyList(),
) {
    fun find(name: String): CommandSpec? {
        val wanted = name.uppercase()
        return commands.firstOrNull { it.name.uppercase() == wanted }
    }

    fun byCode(code: Int): CommandSpec? = commands.firstOrNull { it.code == code }

    fun ackText(ack: Int): String = acks[ack] ?: "неизвестный код"
}

// --------------------------------------------------------------------------- loading

private object Required

/** Typed access to one TOML table, with Russian error messages and typo detection. */
private class Section(data: Any?, val where: String) {
    val data: Map<String, Any?>
    val used = mutableSetOf<String>()

    init {
        if (data !is Map<*, *>) throw ProfileException("$where: ожидалась таблица (секция), получено ${typeRu(data)}")
        @Suppress("UNCHECKED_CAST")
        this.data = data as Map<String, Any?>
    }

    fun path(key: String) = if (where.isNotEmpty()) "$where.$key" else key

    fun raw(key: String, default: Any? = Required): Any? {
        used.add(key)
        if (!data.containsKey(key)) {
            if (default === Required) throw ProfileException("${path(key)}: обязательный параметр не задан")
            return default
        }
        return data[key]
    }

    fun long(key: String, default: Any? = Required, lo: Long? = null, hi: Long? = null): Long {
        val value = raw(key, default)
        if (value !is Long) throw ProfileException("${path(key)}: ожидалось целое число, получено ${typeRu(value)}")
        if ((lo != null && value < lo) || (hi != null && value > hi)) {
            throw ProfileException("${path(key)}: значение $value вне диапазона $lo…$hi")
        }
        return value
    }

    fun int(key: String, default: Any? = Required, lo: Long? = null, hi: Long? = null): Int =
        long(key, (default as? Int)?.toLong() ?: default, lo, hi).toInt()

    fun double(key: String, default: Any? = Required, lo: Double? = null): Double {
        val value = raw(key, default)
        if (value !is Long && value !is Double) {
            throw ProfileException("${path(key)}: ожидалось число, получено ${typeRu(value)}")
        }
        val number = (value as Number).toDouble()
        if (lo != null && number < lo) throw ProfileException("${path(key)}: значение должно быть не меньше ${pyFloat(lo)}")
        return number
    }

    fun bool(key: String, default: Any? = Required): Boolean {
        val value = raw(key, default)
        if (value !is Boolean) throw ProfileException("${path(key)}: ожидалось true или false, получено ${typeRu(value)}")
        return value
    }

    fun str(key: String, default: Any? = Required, choices: List<String>? = null): String {
        val value = raw(key, default)
        if (value !is String) throw ProfileException("${path(key)}: ожидалась строка в кавычках, получено ${typeRu(value)}")
        if (choices != null && value !in choices) {
            throw ProfileException("${path(key)}: недопустимое значение «$value», допустимо: ${choices.joinToString(", ")}")
        }
        return value
    }

    fun strList(key: String, default: Any? = Required): List<String> {
        var value = raw(key, default)
        if (value is String) value = listOf(value)
        if (value !is List<*> || !value.all { it is String }) {
            throw ProfileException("${path(key)}: ожидалась строка или список строк")
        }
        return value.map { it as String }
    }

    fun section(key: String): Section = Section(raw(key, emptyMap<String, Any?>()), path(key))

    fun tableList(key: String): List<Section> {
        val value = raw(key, emptyList<Any?>())
        if (value !is List<*>) throw ProfileException("${path(key)}: ожидался список таблиц")
        return value.mapIndexed { i, item -> Section(item, "${path(key)}[${i + 1}]") }
    }

    fun finish() {
        val unknown = (data.keys - used).sorted()
        if (unknown.isNotEmpty()) {
            throw ProfileException("${where.ifEmpty { "корень файла" }}: неизвестные параметры: ${unknown.joinToString(", ")} (опечатка?)")
        }
    }
}

/** Python's repr of a float: 2.0, 0.01, 1e+20. */
fun pyFloat(value: Double): String {
    if (value == Math.floor(value) && kotlin.math.abs(value) < 1e16) return "${value.toLong()}.0"
    return value.toString().replace("E", "e+").replace("e+-", "e-")
}

private fun typeRu(value: Any?): String = when (value) {
    is Boolean -> "логическое значение"
    is Long, is Int -> "целое число $value"
    is Double -> "дробное число ${pyFloat(value)}"
    is String -> "строка «$value»"
    is List<*> -> "список"
    is Map<*, *> -> "таблица"
    null -> "ничего"
    else -> value.javaClass.simpleName
}

private fun parseCrc(sec: Section): Crc8 {
    val value = sec.raw("crc", "CRC-8/MAXIM-DOW")
    if (value is String) {
        return Crc8.PRESETS[value] ?: throw ProfileException(
            "packet.crc: неизвестный вариант «$value», допустимо: ${Crc8.PRESETS.keys.joinToString(", ")} " +
                "или таблица { poly = …, init = …, refin = …, refout = …, xorout = … }"
        )
    }
    val crc = Section(value, "packet.crc")
    val result = Crc8(
        name = "custom",
        poly = crc.int("poly", lo = 0, hi = 0xFF),
        init = crc.int("init", 0L, lo = 0, hi = 0xFF),
        refin = crc.bool("refin", false),
        refout = crc.bool("refout", false),
        xorout = crc.int("xorout", 0L, lo = 0, hi = 0xFF),
    )
    crc.finish()
    return result
}

private fun parseParam(sec: Section): ParamSpec {
    val name = sec.str("name")
    val typeName = sec.str("type", choices = PARAM_TYPES.keys.toList())
    val (lo, hi) = typeRange(typeName)
    val pMin = sec.long("min", lo, lo = lo, hi = hi)
    val pMax = sec.long("max", hi, lo = lo, hi = hi)
    if (pMin > pMax) throw ProfileException("${sec.where}: min больше max")
    val spec = ParamSpec(name, typeName, pMin, pMax, sec.str("description", ""))
    sec.finish()
    return spec
}

private fun parseField(sec: Section): FieldSpec {
    val scale = sec.raw("scale", null)
    if (scale != null && scale !is Long && scale !is Double) throw ProfileException("${sec.where}.scale: ожидалось число")
    val validBit = sec.raw("valid_bit", null)
    val spec = FieldSpec(
        name = sec.str("name"),
        type = sec.str("type", choices = PARAM_TYPES.keys.toList()),
        description = sec.str("description", ""),
        scale = (scale as? Number)?.toDouble(),
        unit = sec.str("unit", ""),
        validBit = if (validBit == null) null else sec.int("valid_bit", lo = 0, hi = 31),
        validMask = sec.bool("valid_mask", false),
    )
    sec.finish()
    return spec
}

private fun checkValidityMask(sec: Section, reply: List<FieldSpec>) {
    val masks = reply.filter { it.validMask }
    if (masks.size > 1) throw ProfileException("${sec.where}.reply: valid_mask = true может быть только у одного поля")
    for ((i, field) in reply.withIndex()) {
        val bit = field.validBit ?: continue
        val where = "${sec.where}.reply[${i + 1}].valid_bit"
        if (masks.isEmpty()) throw ProfileException("$where: нет поля с valid_mask = true, где искать этот бит")
        if (bit >= masks[0].size * 8) throw ProfileException("$where: в поле ${masks[0].name} нет бита $bit")
    }
}

private fun parseCommand(sec: Section): CommandSpec {
    val name = sec.str("name")
    val stripped = name.replace("_", "")
    if (name.isEmpty() || stripped.isEmpty() || !stripped.all { it.isLetterOrDigit() } || name[0].isDigit()) {
        throw ProfileException("${sec.where}.name: «$name» — имя должно состоять из букв, цифр и _")
    }
    val spec = CommandSpec(
        name = name,
        code = sec.int("code", lo = 0, hi = 0xFF),
        params = sec.tableList("params").map { parseParam(it) },
        description = sec.str("description", ""),
        reply = sec.tableList("reply").map { parseField(it) },
    )
    sec.finish()
    checkValidityMask(sec, spec.reply)
    return spec
}

private fun parseButton(sec: Section): ButtonSpec {
    val command = sec.strList("command").map { it.trim() }
    if (command.isEmpty() || command.any { it.isEmpty() }) {
        throw ProfileException("${sec.where}.command: укажите команду, например \"LED 0\"")
    }
    val spec = ButtonSpec(command = command, label = sec.str("label", "").trim(), key = sec.str("key", "").trim())
    sec.finish()
    return spec
}

fun parseProfile(data: Map<String, Any?>, source: String = ""): Profile {
    val root = Section(data, "")

    val meta = root.section("profile")
    val name = meta.str("name", if (source.isNotEmpty()) java.io.File(source).nameWithoutExtension else "без имени")
    val description = meta.str("description", "")
    meta.finish()

    val pk = root.section("packet")
    val syncRaw = pk.raw("sync", listOf(0xACL, 0x53L))
    if (syncRaw !is List<*> || syncRaw.isEmpty() || !syncRaw.all { it is Long && it in 0..0xFF }) {
        throw ProfileException("packet.sync: ожидался непустой список байт, например [0xAC, 0x53]")
    }
    val packet = PacketFormat(
        sync = syncRaw.map { (it as Long).toInt() },
        address = pk.int("address", 1L, lo = 0, hi = 0xFF),
        crc = parseCrc(pk),
        sqnModulo = pk.int("sqn_modulo", 255L, lo = 1, hi = 256),
    )
    val byteOrder = pk.str("byte_order", "little", choices = listOf("little", "big"))
    pk.finish()

    val ackSec = root.section("acks")
    val acks = linkedMapOf<Int, String>()
    for (key in ackSec.data.keys.toList()) {
        val code = parsePythonInt(key, leadingZeros = false)
            ?: throw ProfileException("acks: ключ «$key» должен быть числом (0, 1, 0x02…)")
        acks[code.toLongSaturated().toInt()] = ackSec.str(key)
    }
    ackSec.finish()

    val commands = root.tableList("command").map { parseCommand(it) }
    val seenNames = mutableSetOf<String>()
    val seenCodes = mutableMapOf<Int, String>()
    for (spec in commands) {
        if (!seenNames.add(spec.name.uppercase())) throw ProfileException("command: имя ${spec.name} встречается дважды")
        seenCodes[spec.code]?.let {
            throw ProfileException("command: код 0x${hexByte(spec.code)} занят и $it, и ${spec.name}")
        }
        seenCodes[spec.code] = spec.name
    }

    val ln = root.section("link")
    val link = LinkSettings(
        baudrate = ln.int("baudrate", 19200L, lo = 300, hi = 4_000_000),
        waitForReply = ln.bool("wait_for_reply", true),
        replyTimeoutMs = ln.int("reply_timeout_ms", 200L, lo = 1, hi = 60_000),
        retries = ln.int("retries", 3L, lo = 0, hi = 100),
        retryIntervalMs = ln.int("retry_interval_ms", 1000L, lo = 0, hi = 60_000),
        lostAfterFailures = ln.int("lost_after_failures", 3L, lo = 1, hi = 1000),
        keepaliveCommand = ln.str("keepalive_command", ""),
        keepalivePeriodMs = ln.int("keepalive_period_ms", 1000L, lo = 50, hi = 600_000),
        keepaliveEnabled = ln.bool("keepalive_enabled", true),
        frameTimeoutMs = ln.int("frame_timeout_ms", 100L, lo = 1, hi = 10_000),
    )
    ln.finish()

    val dr = root.section("drive")
    var drive = DriveSettings(
        mode = dr.str("mode", "speed_angle", choices = DRIVE_MODES),
        command = dr.strList("command", emptyList<String>()),
        stop = dr.strList("stop", emptyList<String>()),
        brake = dr.strList("brake", emptyList<String>()),
        maxSpeed = dr.long("max_speed", 127L, lo = 1, hi = 1L shl 31),
        maxAngle = dr.long("max_angle", 127L, lo = 1, hi = 1L shl 31),
        invertSpeed = dr.bool("invert_speed", false),
        invertAngle = dr.bool("invert_angle", false),
        resendMs = dr.int("resend_ms", 200L, lo = 20, hi = 60_000),
        minIntervalMs = dr.int("min_interval_ms", 100L, lo = 0, hi = 60_000),
        accel = dr.double("accel", 2.0, lo = 0.01),
        decel = dr.double("decel", 3.0, lo = 0.01),
        steerRate = dr.double("steer_rate", 5.0, lo = 0.01),
        centerRate = dr.double("center_rate", 8.0, lo = 0.01),
    )
    dr.finish()
    if (drive.brake.isEmpty() && drive.stop.isNotEmpty()) drive = drive.copy(brake = drive.stop)

    val ks = root.section("keys")
    val keys = KeySettings(
        forward = ks.str("forward", "W"),
        backward = ks.str("backward", "S"),
        left = ks.str("left", "A"),
        right = ks.str("right", "D"),
        stop = ks.str("stop", "Space"),
    )
    ks.finish()

    val gp = root.section("gamepad")
    val gamepad = GamepadSettings(
        enabled = gp.bool("enabled", true),
        throttle = gp.str("throttle", "auto", choices = GAMEPAD_THROTTLES),
        steering = gp.str("steering", "left_stick", choices = GAMEPAD_STICKS),
        deadzone = gp.double("deadzone", 0.15, lo = 0.0),
        stopButton = gp.str("stop_button", "B", choices = GAMEPAD_BUTTONS),
    )
    gp.finish()
    if (gamepad.deadzone >= 1.0) throw ProfileException("gamepad.deadzone: должно быть меньше 1.0")

    val buttons = root.tableList("button").map { parseButton(it) }

    root.finish()

    val profile = Profile(
        name = name,
        description = description,
        source = source,
        packet = packet,
        byteOrder = byteOrder,
        acks = acks,
        commands = commands,
        link = link,
        drive = drive,
        keys = keys,
        gamepad = gamepad,
        buttons = buttons,
    )
    // Templates reference commands by name; check them now rather than mid-drive.
    checkProfileTemplates(profile)
    return profile
}

fun parseProfileText(text: String, source: String = ""): Profile {
    val data = try {
        Toml.parse(text)
    } catch (e: TomlException) {
        throw ProfileException("ошибка синтаксиса TOML: ${e.message}")
    }
    return parseProfile(data, source)
}

fun loadProfile(file: java.io.File): Profile {
    val text = try {
        file.readText(Charsets.UTF_8).removePrefix("﻿")
    } catch (e: java.io.IOException) {
        throw ProfileException("не удалось прочитать файл ${file.path}: ${e.message}")
    }
    return parseProfileText(text, source = file.path)
}
