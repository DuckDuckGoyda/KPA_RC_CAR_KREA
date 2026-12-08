package com.rccar.controller

import com.rccar.controller.core.Toml
import com.rccar.controller.core.TomlException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TomlTest {
    private fun parseError(text: String): TomlException {
        try {
            Toml.parse(text)
        } catch (e: TomlException) {
            return e
        }
        fail("no error for: $text")
        throw AssertionError()
    }

    @Test
    fun scalars() {
        val data = Toml.parse(
            """
            a = 10
            b = 0x0A        # comment
            c = -3
            d = 1_000
            e = 0b101
            f = 0o17
            g = 2.0
            h = 1e3
            i = true
            j = "x\ty\u00e9\"q\""
            k = 'C:\path'
            l = ""${'"'}
            line1
            line2""${'"'}
            m = '''
            raw\n'''
            n = -inf
            """.trimIndent()
        )
        assertEquals(10L, data["a"])
        assertEquals(10L, data["b"])
        assertEquals(-3L, data["c"])
        assertEquals(1000L, data["d"])
        assertEquals(5L, data["e"])
        assertEquals(15L, data["f"])
        assertEquals(2.0, data["g"])
        assertEquals(1000.0, data["h"])
        assertEquals(true, data["i"])
        assertEquals("x\tyé\"q\"", data["j"])
        assertEquals("C:\\path", data["k"])
        assertEquals("line1\nline2", data["l"])
        assertEquals("raw\\n", data["m"])
        assertEquals(Double.NEGATIVE_INFINITY, data["n"])
    }

    @Test
    fun tablesArraysAndInlineTables() {
        val data = Toml.parse(
            """
            [profile]
            name = "Трахтор"

            [acks]
            0 = "ok"
            1 = "bad"

            [[command]]
            name = "A"
            params = [
                { name = "speed", type = "int8", min = -127, max = 127 },  # first
                { name = "angle", type = "int8" },
            ]

            [[command]]
            name = "B"
            sync = [0xAC, 0x53]

            [a.b]
            c.d = 1
            "quoted key" = 2
            """.trimIndent()
        )
        assertEquals("Трахтор", (data["profile"] as Map<*, *>)["name"])
        assertEquals(listOf("0", "1"), (data["acks"] as Map<*, *>).keys.toList())
        val commands = data["command"] as List<*>
        assertEquals(2, commands.size)
        val params = (commands[0] as Map<*, *>)["params"] as List<*>
        assertEquals(-127L, (params[0] as Map<*, *>)["min"])
        assertEquals(listOf(0xACL, 0x53L), (commands[1] as Map<*, *>)["sync"])
        val b = (data["a"] as Map<*, *>)["b"] as Map<*, *>
        assertEquals(1L, (b["c"] as Map<*, *>)["d"])
        assertEquals(2L, b["quoted key"])
    }

    @Test
    fun crlfAndBom() {
        val data = Toml.parse("\uFEFF[link]\r\nbaudrate = 19200\r\n")
        assertEquals(19200L, (data["link"] as Map<*, *>)["baudrate"])
    }

    @Test
    fun errorsNameTheLine() {
        assertEquals(1, parseError("[link\n").line)
        assertEquals(2, parseError("a = 1\na = 2\n").line)
        assertTrue(parseError("a = 1\na = 2\n").message!!.contains("задан дважды"))
        assertTrue(parseError("x = hello").message!!.contains("в кавычки"))
        assertTrue(parseError("x = \"open").message!!.contains("не закрыта"))
        assertTrue(parseError("x = 1 2").message!!.contains("только комментарий"))
        assertTrue(parseError("x = 007").message!!.contains("неверное значение"))
        assertTrue(parseError("x = 1979-05-27").message!!.contains("даты"))
        assertTrue(parseError("[a]\n[a]\n").message!!.contains("дважды"))
        assertTrue(parseError("x = { a = 1,\n b = 2 }").message!!.contains("переносить"))
        assertTrue(parseError("x = [1, 2").message!!.contains("ожидалось значение") || parseError("x = [1, 2").message!!.contains("не закрыт"))
        assertTrue(parseError("a = [1]\n[[a]]\n").message!!.contains("массивом таблиц"))
    }
}
