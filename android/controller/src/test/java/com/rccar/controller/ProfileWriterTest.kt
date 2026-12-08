package com.rccar.controller

import com.rccar.controller.core.ButtonSpec
import com.rccar.controller.core.KeyBindingException
import com.rccar.controller.core.KeyCombo
import com.rccar.controller.core.KeyMap
import com.rccar.controller.core.Keys
import com.rccar.controller.core.ProfileWriter
import com.rccar.controller.core.loadProfile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProfileWriterTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val horn = ButtonSpec(command = listOf("SS_SA 0 0", "LED 1"), label = "Всё \"стоп\"", key = "Num+5")

    private fun profileFile(): File = File(tmp.root, "default.toml").also { TestSupport.defaultProfileFile.copyTo(it) }

    @Test
    fun savingTheSameButtonsChangesNothing() {
        val file = profileFile()
        val before = file.readBytes()
        ProfileWriter.saveButtons(file, loadProfile(file).buttons)
        assertArrayEquals(before, file.readBytes())
    }

    @Test
    fun editKeepsEverythingElse() {
        val file = profileFile()
        val old = loadProfile(file)
        val textBefore = file.readText()
        val buttons = listOf(old.buttons[1], horn)
        ProfileWriter.saveButtons(file, buttons)

        val new = loadProfile(file)
        assertEquals(buttons, new.buttons)
        assertEquals(old.copy(buttons = emptyList()), new.copy(buttons = emptyList()))
        val text = file.readText()
        for (line in textBefore.lines()) if (line.startsWith("#")) assertTrue(line, text.contains(line))
        assertTrue(text.contains("label = \"Всё \\\"стоп\\\"\""))
        assertTrue(text.contains("command = [\"SS_SA 0 0\", \"LED 1\"]"))
    }

    @Test
    fun removeAllThenAddAgain() {
        val file = profileFile()
        ProfileWriter.saveButtons(file, emptyList())
        assertFalse(file.readText().contains("\n[[button]]"))
        assertTrue(loadProfile(file).buttons.isEmpty())
        ProfileWriter.saveButtons(file, listOf(horn))
        assertEquals(listOf(horn), loadProfile(file).buttons)
    }

    @Test
    fun blocksInTheMiddleOfAFile() {
        val text = "[[command]]\nname = \"LED\"\ncode = 0xFE\nparams = [{ name = \"s\", type = \"uint8\" }]\n\n" +
            "[[button]]\ncommand = \"LED 0\"\n\n" +
            "# ---- keys\n" +
            "[keys]\nforward = \"W\"\n"
        val result = ProfileWriter.replaceButtons(text, listOf(ButtonSpec(listOf("LED 1"), key = "2")))
        assertEquals(
            "[[command]]\nname = \"LED\"\ncode = 0xFE\nparams = [{ name = \"s\", type = \"uint8\" }]\n\n" +
                "[[button]]\ncommand = \"LED 1\"\nkey = \"2\"\n\n" +
                "# ---- keys\n" +
                "[keys]\nforward = \"W\"\n",
            result,
        )
    }

    @Test
    fun lineEndingsAreKept() {
        val result = ProfileWriter.replaceButtons("[profile]\r\nname = \"x\"\r\n", listOf(ButtonSpec(listOf("A"))))
        assertEquals("[profile]\r\nname = \"x\"\r\n\r\n[[button]]\r\ncommand = \"A\"\r\n", result)
    }

    @Test
    fun brokenFileIsLeftAlone() {
        val file = profileFile()
        file.writeText("[link\n")
        assertThrowsMessage("кнопки не сохранены") { ProfileWriter.saveButtons(file, listOf(horn)) }
        assertEquals("[link\n", file.readText())
    }

    @Test
    fun invalidButtonIsNotWritten() {
        val file = profileFile()
        val before = file.readBytes()
        assertThrowsMessage("неизвестная команда") { ProfileWriter.saveButtons(file, listOf(ButtonSpec(listOf("HORN 5")))) }
        assertArrayEquals(before, file.readBytes())
    }

    // ------------------------------------------------------------------ keys

    private val drive = mapOf("forward" to "W", "backward" to "S", "left" to "A", "right" to "D", "stop" to "Space")

    @Test
    fun drivingKeysIgnoreModifiers() {
        val keymap = KeyMap(drive)
        assertEquals("forward", keymap.actionFor(KeyCombo("W", KeyCombo.SHIFT)))
        assertEquals("forward", keymap.actionFor(KeyCombo(Keys.canonicalKey("ц")!!)))
    }

    @Test
    fun buttonKeysMatchExactly() {
        val keymap = Keys.buttonKeyMap(listOf("1", "Num+1", "Ctrl+1", "F2", "Р"), drive)
        assertEquals("1", keymap.actionFor(KeyCombo("1")))
        assertEquals("2", keymap.actionFor(KeyCombo("1", KeyCombo.KEYPAD)))
        assertEquals("3", keymap.actionFor(KeyCombo("1", KeyCombo.CTRL)))
        assertEquals("4", keymap.actionFor(KeyCombo("F2")))
        assertEquals("5", keymap.actionFor(KeyCombo("H"))) // "Р" is H with the Russian layout
        assertNull(keymap.actionFor(KeyCombo("2")))
    }

    @Test
    fun refusedButtonKeys() {
        val cases = mapOf(
            "W" to "занята управлением (вперёд)",
            "Ctrl+A" to "занята управлением (влево)",
            "Ц" to "занята управлением (вперёд)",
            "Space" to "стоп",
            "Esc" to "аварийная остановка",
            "F1" to "сочетание самой программы",
            "Ctrl+R" to "сочетание самой программы",
            "nonsense" to "не удалось распознать",
        )
        for ((name, fragment) in cases) assertTrue(name, Keys.buttonKeyProblem(name, drive)!!.contains(fragment))
    }

    @Test
    fun allowedButtonKeys() {
        for (name in listOf("1", "Num+1", "H", "F2", "Shift+F1", "Ctrl+L", "Num++")) assertNull(name, Keys.buttonKeyProblem(name, drive))
        assertEquals("Ctrl+L", Keys.text(Keys.parse("ctrl+l")))
        assertEquals("Num+1", Keys.text(Keys.parse("Num+1")))
    }

    @Test
    fun duplicateButtonKeys() {
        try {
            Keys.buttonKeyMap(listOf("1", "", "1"), drive)
            fail()
        } catch (e: KeyBindingException) {
            assertEquals("button[3].key", e.where)
        }
    }
}
