package com.rccar.controller.core

/**
 * Key names for a hardware keyboard (rc_controller/gui/keyboard.py), without Android or Qt types.
 *
 * Names follow Qt's portable text, so the same profile works on the PC and on the phone:
 * "W", "1", "F2", "Space", "Num+1" (numeric keypad), "Ctrl+L". A Cyrillic letter means the
 * physical key under it ("Ц" is W). Driving keys ignore modifiers; button-pad keys match exactly.
 */
data class KeyCombo(val key: String, val mods: Int = 0) {
    companion object {
        const val CTRL = 1
        const val ALT = 2
        const val SHIFT = 4
        const val META = 8
        const val KEYPAD = 16
    }
}

class KeyBindingException(val where: String, val reason: String) : IllegalArgumentException("$where: $reason")

object Keys {
    private const val QWERTY = "QWERTYUIOPASDFGHJKLZXCVBNM"
    private const val JCUKEN = "ЙЦУКЕНГШЩЗФЫВАПРОЛДЯЧСМИТЬ"

    /** Canonical (Qt) names of the non-character keys, by lowercase alias. */
    private val NAMED: Map<String, String> = buildMap {
        val names = listOf(
            "Space", "Esc", "Tab", "Backtab", "Backspace", "Return", "Enter", "Ins", "Del", "Pause", "Print",
            "Home", "End", "Left", "Up", "Right", "Down", "PgUp", "PgDown", "Menu",
        )
        for (name in names) put(name.lowercase(), name)
        put("escape", "Esc")
        put("insert", "Ins")
        put("delete", "Del")
        put("pageup", "PgUp")
        put("pagedown", "PgDown")
        put("пробел", "Space")
        for (n in 1..35) put("f$n", "F$n")
    }

    private val MODIFIER_NAMES = mapOf(
        "ctrl" to KeyCombo.CTRL, "control" to KeyCombo.CTRL, "alt" to KeyCombo.ALT, "shift" to KeyCombo.SHIFT,
        "meta" to KeyCombo.META, "win" to KeyCombo.META, "num" to KeyCombo.KEYPAD,
    )

    // Taken by the program itself (help, macro tab, profile reload); a button bound to one would never fire.
    val RESERVED_SHORTCUTS = listOf("F1", "F5", "Ctrl+R", "Ctrl+S", "Ctrl+Q")
    val DRIVE_ACTION_NAMES = mapOf("forward" to "вперёд", "backward" to "назад", "left" to "влево", "right" to "вправо", "stop" to "стоп")

    /** Key name ("W", "Num+1", "Ctrl+H", "F2") -> KeyCombo. Throws IllegalArgumentException. */
    fun parse(name: String): KeyCombo {
        val text = name.trim()
        require(text.isNotEmpty()) { name }
        var mods = 0
        var rest = text
        // "Ctrl++" means Ctrl and the plus key, so split off modifiers one at a time.
        while (true) {
            val plus = rest.indexOf('+')
            if (plus <= 0 || plus == rest.length - 1) break
            val mod = MODIFIER_NAMES[rest.substring(0, plus).trim().lowercase()] ?: break
            mods = mods or mod
            rest = rest.substring(plus + 1)
        }
        return KeyCombo(canonicalKey(rest.trim()) ?: throw IllegalArgumentException(name), mods)
    }

    /** "w" -> "W", "ц" -> "W", "esc" -> "Esc", "f2" -> "F2"; null if unknown. */
    fun canonicalKey(text: String): String? {
        if (text.isEmpty()) return null
        NAMED[text.lowercase()]?.let { return it }
        if (text.length != 1) return null
        val c = text[0].uppercaseChar()
        val cyr = JCUKEN.indexOf(c)
        if (cyr >= 0) return QWERTY[cyr].toString()
        if (c in 'A'..'Z' || c in '0'..'9') return c.toString()
        if (c in "-=[];',./\\`+*") return c.toString()
        return null
    }

    fun text(combo: KeyCombo): String {
        val parts = mutableListOf<String>()
        if (combo.mods and KeyCombo.CTRL != 0) parts.add("Ctrl")
        if (combo.mods and KeyCombo.ALT != 0) parts.add("Alt")
        if (combo.mods and KeyCombo.SHIFT != 0) parts.add("Shift")
        if (combo.mods and KeyCombo.META != 0) parts.add("Meta")
        if (combo.mods and KeyCombo.KEYPAD != 0) parts.add("Num")
        parts.add(combo.key)
        return parts.joinToString("+")
    }

    /** Why [name] can't be a button key, or null if it can. */
    fun buttonKeyProblem(name: String, driveKeys: Map<String, String>): String? {
        val combo = try {
            parse(name)
        } catch (e: IllegalArgumentException) {
            return "не удалось распознать клавишу «$name»"
        }
        if (combo.key == "Esc") return "Esc — всегда аварийная остановка"
        for ((action, driveName) in driveKeys) {
            val driveKey = try {
                parse(driveName).key
            } catch (e: IllegalArgumentException) {
                continue
            }
            if (driveKey == combo.key) return "клавиша ${combo.key} занята управлением (${DRIVE_ACTION_NAMES[action] ?: action})"
        }
        for (shortcut in RESERVED_SHORTCUTS) {
            if (parse(shortcut) == combo) return "$shortcut — сочетание самой программы"
        }
        return null
    }

    fun sameKey(a: String, b: String): Boolean = try {
        parse(a) == parse(b)
    } catch (e: IllegalArgumentException) {
        false
    }

    /** Key map for the button pad (actions are 1-based button numbers). Throws KeyBindingException. */
    fun buttonKeyMap(keys: List<String>, driveKeys: Map<String, String>): KeyMap {
        val where = "button[%s].key"
        keys.forEachIndexed { i, name ->
            if (name.isNotEmpty()) {
                buttonKeyProblem(name, driveKeys)?.let { throw KeyBindingException(where.format(i + 1), it) }
            }
        }
        val bindings = linkedMapOf<String, String>()
        keys.forEachIndexed { i, name -> if (name.isNotEmpty()) bindings[(i + 1).toString()] = name }
        return KeyMap(bindings, exact = true, where = where)
    }
}

/** action -> key name; [where] formats an action into an error location. */
class KeyMap(bindings: Map<String, String>, private val exact: Boolean = false, where: String = "keys.%s") {
    private val byKey = mutableMapOf<KeyCombo, String>()

    init {
        for ((action, name) in bindings) {
            val combo = try {
                Keys.parse(name)
            } catch (e: IllegalArgumentException) {
                throw KeyBindingException(where.format(action), "не удалось распознать клавишу «$name»")
            }
            val key = if (exact) combo else KeyCombo(combo.key, 0)
            byKey[key]?.let { other ->
                throw KeyBindingException(where.format(action), "клавиша «$name» уже занята (${where.format(other)})")
            }
            byKey[key] = action
        }
    }

    fun actionFor(combo: KeyCombo): String? = byKey[if (exact) combo else KeyCombo(combo.key, 0)]
}
