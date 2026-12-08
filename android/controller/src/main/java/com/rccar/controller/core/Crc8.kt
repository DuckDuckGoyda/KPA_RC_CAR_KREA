package com.rccar.controller.core

/**
 * Parametrised CRC-8 (Rocksoft/Williams model), as in rc_controller/protocol/crc.py.
 *
 * The project uses CRC-8/MAXIM-DOW; the other presets stay selectable through the profile
 * in case the firmware ends up computing something else.
 */
data class Crc8(
    val name: String,
    val poly: Int,
    val init: Int = 0x00,
    val refin: Boolean = false,
    val refout: Boolean = false,
    val xorout: Int = 0x00,
) {
    init {
        for ((field, value) in listOf("poly" to poly, "init" to init, "xorout" to xorout)) {
            require(value in 0..0xFF) { "CRC $field must fit in one byte, got 0x${value.toString(16)}" }
        }
    }

    private val table: IntArray by lazy {
        IntArray(256) { byte ->
            var crc = byte
            repeat(8) { crc = if (crc and 0x80 != 0) ((crc shl 1) xor poly) and 0xFF else (crc shl 1) and 0xFF }
            crc
        }
    }

    fun compute(data: ByteArray, from: Int = 0, to: Int = data.size): Int {
        var crc = init
        for (i in from until to) {
            val b = data[i].toInt() and 0xFF
            crc = table[crc xor (if (refin) reflect8(b) else b)]
        }
        if (refout) crc = reflect8(crc)
        return crc xor xorout
    }

    /** CRC of "123456789", the standard catalogue check value. */
    val check: Int get() = compute("123456789".toByteArray(Charsets.US_ASCII))

    companion object {
        fun reflect8(value: Int): Int {
            var v = value
            var result = 0
            repeat(8) {
                result = (result shl 1) or (v and 1)
                v = v ushr 1
            }
            return result
        }

        val PRESETS: Map<String, Crc8> = listOf(
            // Dallas/Maxim 1-Wire CRC. check = 0xA1. This is the project default.
            Crc8("CRC-8/MAXIM-DOW", poly = 0x31, init = 0x00, refin = true, refout = true),
            // Same polynomial, no reflection, zero init. check = 0xA2.
            Crc8("CRC-8/0x31", poly = 0x31),
            // Same polynomial, init 0xFF (also used by Sensirion sensors). check = 0xF7.
            Crc8("CRC-8/NRSC-5", poly = 0x31, init = 0xFF),
            // The most common CRC-8 overall (poly 0x07).
            Crc8("CRC-8/SMBUS", poly = 0x07),
        ).associateBy { it.name }

        val DEFAULT: Crc8 = PRESETS.getValue("CRC-8/MAXIM-DOW")
    }
}
