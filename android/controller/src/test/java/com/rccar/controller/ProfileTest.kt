package com.rccar.controller

import com.rccar.controller.TestSupport.bytes
import com.rccar.controller.TestSupport.defaultData
import com.rccar.controller.TestSupport.profile
import com.rccar.controller.TestSupport.table
import com.rccar.controller.TestSupport.tables
import com.rccar.controller.core.ButtonSpec
import com.rccar.controller.core.CommandException
import com.rccar.controller.core.Help
import com.rccar.controller.core.ProfileException
import com.rccar.controller.core.decodeReply
import com.rccar.controller.core.describePayload
import com.rccar.controller.core.encodeCommand
import com.rccar.controller.core.parseProfile
import com.rccar.controller.core.renderTemplate
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

fun assertThrowsMessage(fragment: String, block: () -> Unit): Throwable {
    try {
        block()
    } catch (e: Exception) {
        assertTrue("«${e.message}» should contain «$fragment»", e.message!!.contains(fragment))
        return e
    }
    fail("expected an error containing «$fragment»")
    error("unreachable")
}

class ProfileTest {
    @Test
    fun defaultProfileLoads() {
        assertEquals(0x03, profile.find("ss_sa")!!.code)
        assertEquals("GET_TEL", profile.byCode(0x04)!!.name)
        assertEquals(listOf(0xAC, 0x53), profile.packet.sync)
        assertEquals("CRC-8/MAXIM-DOW", profile.packet.crc.name)
        assertEquals(19200, profile.link.baudrate)
        assertEquals("ошибка CRC", profile.ackText(2))
        assertEquals("Трахтор", profile.name)
        assertEquals(listOf("SS_SA {speed} {angle}"), profile.drive.command)
    }

    @Test
    fun minimalProfileUsesDefaults() {
        val p = parseProfile(mapOf("command" to listOf(mapOf("name" to "PING", "code" to 1L))))
        assertEquals(19200, p.link.baudrate)
        assertTrue(p.drive.command.isEmpty())
    }

    @Test
    fun unknownKeyIsReported() {
        val data = defaultData()
        data.table("link")["keepalive_comand"] = "GET_TEL"
        assertThrowsMessage("keepalive_comand") { parseProfile(data) }
    }

    @Test
    fun badParamTypeIsReported() {
        val data = defaultData()
        data.tables("command")[0].tables("params")[0]["type"] = "int9"
        assertThrowsMessage("command[1].params[1].type") { parseProfile(data) }
    }

    @Test
    fun duplicateCodesRejected() {
        val data = defaultData()
        data.tables("command")[1]["code"] = data.tables("command")[0]["code"]
        assertThrowsMessage("код 0x01") { parseProfile(data) }
    }

    @Test
    fun driveTemplateCheckedAgainstRanges() {
        val data = defaultData()
        data.table("drive")["max_speed"] = 200L
        assertThrowsMessage("drive.command") { parseProfile(data) }
    }

    @Test
    fun driveTemplateUnknownCommand() {
        val data = defaultData()
        data.table("drive")["stop"] = listOf("HALT")
        assertThrowsMessage("HALT") { parseProfile(data) }
    }

    @Test
    fun customCrcTable() {
        val data = defaultData()
        data.table("packet")["crc"] = mapOf("poly" to 0x07L)
        assertEquals(0xF4, parseProfile(data).packet.crc.check)
    }

    @Test
    fun brakeDefaultsToStop() {
        val data = defaultData()
        data.table("drive").remove("brake")
        assertEquals(listOf("SS_SA 0 0"), parseProfile(data).drive.brake)
    }

    @Test
    fun validityBitsNeedAMask() {
        val data = defaultData()
        val telemetry = data.tables("command").first { it["name"] == "GET_TEL" }
        telemetry.tables("reply").last()["valid_mask"] = false
        assertThrowsMessage("reply[2].valid_bit: нет поля с valid_mask") { parseProfile(data) }
        telemetry.tables("reply").last()["valid_mask"] = true
        telemetry.tables("reply")[1]["valid_bit"] = 8L
        assertThrowsMessage("нет бита 8") { parseProfile(data) }
    }

    @Test
    fun wrongTypesHaveRussianMessages() {
        val data = defaultData()
        data.table("link")["retries"] = "три"
        assertThrowsMessage("link.retries: ожидалось целое число, получено строка «три»") { parseProfile(data) }
        val data2 = defaultData()
        data2.table("drive")["accel"] = 0.0
        assertThrowsMessage("drive.accel: значение должно быть не меньше 0.01") { parseProfile(data2) }
    }

    @Test
    fun defaultButtons() {
        assertEquals(listOf("1", "2", "3", "4"), profile.buttons.map { it.key })
        assertEquals(listOf("LED 0"), profile.buttons[0].command)
        assertEquals("Свет вкл", profile.buttons[0].title)
    }

    @Test
    fun buttonCommandListAndTitleFallback() {
        val p = parseProfile(
            mapOf(
                "command" to listOf(mapOf("name" to "PING", "code" to 1L), mapOf("name" to "PONG", "code" to 2L)),
                "button" to listOf(mapOf("command" to listOf("PING", " PONG "))),
            )
        )
        assertEquals(listOf("PING", "PONG"), p.buttons[0].command)
        assertEquals("PING; PONG", p.buttons[0].title)
    }

    @Test
    fun buttonCommandIsCheckedAgainstProfile() {
        val data = defaultData()
        data.tables("button")[1]["command"] = "HORN 5"
        assertThrowsMessage("button[2].command: неизвестная команда") { parseProfile(data) }
    }

    @Test
    fun buttonNeedsACommand() {
        val data = defaultData()
        data.tables("button")[0]["command"] = emptyList<String>()
        assertThrowsMessage("button[1].command") { parseProfile(data) }
    }

    @Test
    fun syntaxErrorsAreProfileErrors() {
        val e = assertThrowsMessage("ошибка синтаксиса TOML: строка 1") {
            com.rccar.controller.core.parseProfileText("[link\n")
        }
        assertTrue(e is ProfileException)
    }

    // ------------------------------------------------------------------ commands

    @Test
    fun namedCommand() {
        val cmd = encodeCommand(profile, "ss_sa 50 -20")
        assertEquals("SS_SA", cmd.name)
        assertEquals("SS_SA 50 -20", cmd.text)
        assertArrayEquals(bytes(0x03, 50, 0xEC), cmd.payload)
    }

    @Test
    fun hexAndBinaryArguments() {
        assertArrayEquals(bytes(0x01, 0x10), encodeCommand(profile, "SET_SPEED 0x10").payload)
        assertArrayEquals(bytes(0x01, 3), encodeCommand(profile, "SET_SPEED 0b11").payload)
    }

    @Test
    fun rawBytes() {
        val cmd = encodeCommand(profile, "0x05 1 -1 255")
        assertArrayEquals(bytes(0x05, 0x01, 0xFF, 0xFF), cmd.payload)
        assertEquals("0x05", cmd.name)
        assertEquals("GET_TEL", encodeCommand(profile, "4").name)
    }

    @Test
    fun commandErrorsAreReadable() {
        assertThrowsMessage("неизвестная команда") { encodeCommand(profile, "FLY 1") }
        assertThrowsMessage("ожидает 2 параметра") { encodeCommand(profile, "SS_SA 1") }
        assertThrowsMessage("вне диапазона -127…127") { encodeCommand(profile, "SET_SPEED -128") }
        assertThrowsMessage("не число") { encodeCommand(profile, "SET_SPEED fast") }
        assertThrowsMessage("один байт") { encodeCommand(profile, "0x05 300") }
    }

    @Test
    fun templateRendering() {
        assertEquals("SS_SA 5 -3", renderTemplate("SS_SA {speed} {angle}", mapOf("speed" to 5L, "angle" to -3L)))
        assertEquals("{x} 5", renderTemplate("{{x}} {speed}", mapOf("speed" to 5L)))
        val e = assertThrowsMessage("неизвестная переменная") { renderTemplate("SS_SA {sped}", mapOf("speed" to 1L)) }
        assertTrue(e is CommandException)
    }

    @Test
    fun describePayloadForLog() {
        assertEquals("SS_SA speed=50 angle=-20", describePayload(profile, bytes(0x03, 50, 0xEC)))
        assertEquals("0x42 [01]", describePayload(profile, bytes(0x42, 1)))
    }

    @Test
    fun decodeTelemetryReply() {
        // PITCH 0x4000 = 2^14 -> 45°, ROLL 0xC000 -> -45°, BAT_LVL 200 -> 78.125 %, VALID 0xBE: bit 6 (PITCH) is 0.
        val data = bytes(5, 0x10, 0x00, 0x00, 0x40, 0x00, 0xC0, 0, 0, 0, 0, 0x20, 0x03, 200, 0xBE)
        val info = decodeReply(profile, profile.find("GET_TEL"), bytes(0) + data)
        assertTrue(info.ok)
        val fields = info.fields.toMap()
        assertEquals("5", fields["TLM_NUM"])
        assertEquals("16", fields["SPEED"])
        assertEquals("45°", fields["PITCH"])
        assertEquals("-45°", fields["ROLL"])
        assertEquals("800", fields["DIST"])
        assertEquals("78.12 %", fields["BAT_LVL"])
        assertEquals("190", fields["VALID"])
        val valid = info.values.associate { it.spec.name to it.valid }
        assertEquals(false, valid["PITCH"])
        assertEquals(true, valid["SPEED"])
        assertEquals(true, valid["BAT_LVL"])
        assertNull(valid["TLM_NUM"])
        assertTrue(info.summary().startsWith("ACK 0: команда принята"))
    }

    @Test
    fun decodeShortAndNackReplies() {
        val info = decodeReply(profile, profile.find("GET_TEL"), bytes(0, 5))
        assertTrue(info.note.contains("меньше"))
        val nack = decodeReply(profile, profile.find("SS_SA"), bytes(3))
        assertFalse(nack.ok)
        assertEquals("недопустимый параметр", nack.ackText)
    }

    @Test
    fun profileHelpPage() {
        val markdown = Help.profileMarkdown(profile.copy(buttons = listOf(ButtonSpec(listOf("LED 0"), "Свет", key = "1"))))
        assertTrue(markdown.contains("| `SS_SA` | 0x03 |"))
        assertTrue(markdown.contains("контроль \"123456789\" = 0xA1"))
        assertTrue(markdown.lines().contains("| Свет | `LED 0` |")) // no key column on the phone
        val html = Help.markdownToHtml(markdown)
        assertTrue(html.contains("<table>"))
        assertTrue(html.contains("<code>SS_SA</code>"))

        val empty = Help.profileMarkdown(profile.copy(buttons = emptyList()))
        assertTrue(empty.contains("на вкладке «Кнопки»"))
    }

    @Test
    fun bundledHelpPagesRender() {
        val pages = java.io.File(TestSupport.resources, "help").listFiles()!!.filter { it.name.endsWith(".md") }
        assertTrue(pages.isNotEmpty())
        for (page in pages) {
            val html = Help.markdownToHtml(page.readText())
            assertTrue(page.name, html.startsWith("<h1>"))
        }
    }

    @Test
    fun androidHelpPagesRender() {
        val pages = TestSupport.androidHelpPages
        assertTrue(pages.size >= 5)
        for (page in pages) {
            assertTrue(page.name, Regex("\\d\\d_[a-z_]+\\.md").matches(page.name))
            val html = Help.markdownToHtml(page.readText())
            assertTrue(page.name, html.startsWith("<h1>"))
        }
    }

    /** The phone is driven with a finger: its help must not send the reader to PC-only things. */
    @Test
    fun androidHelpDescribesThePhoneOnly() {
        val pc = Regex("wasd|клавиатур|клавиш|геймпад|gamepad|xbox|windows|com-порт|\\bf1\\b|\\besc\\b", RegexOption.IGNORE_CASE)
        val texts = TestSupport.androidHelpPages.map { it.name to it.readText() } +
            ("profile page" to Help.profileMarkdown(profile))
        for ((name, text) in texts) {
            val hit = pc.find(text)
            assertNull("$name: «${hit?.value}»", hit)
        }
    }
}
