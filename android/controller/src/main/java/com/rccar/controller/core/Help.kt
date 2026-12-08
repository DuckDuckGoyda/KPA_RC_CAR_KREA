package com.rccar.controller.core

/** Help pages: a page generated from the profile (rc_controller/gui/help_window.py) and a small Markdown renderer. */
object Help {
    const val PROFILE_PAGE_TITLE = "Команды текущего профиля"

    private fun cell(text: String) = text.replace("|", "\\|").replace("\n", " ").ifEmpty { "—" }

    fun profileMarkdown(profile: Profile): String {
        val lines = mutableListOf("# $PROFILE_PAGE_TITLE", "")
        lines.add("**Профиль:** ${profile.name}  ")
        if (profile.description.isNotEmpty()) lines.add("${profile.description}  ")
        lines.add("**Файл:** `${java.io.File(profile.source).name}`")
        lines += listOf("", "Эта страница собирается из файла профиля, поэтому всегда совпадает с тем, что знает программа.", "")

        lines += listOf("## Команды", "", "| Команда | CODE | Параметры | Описание |", "|---|---|---|---|")
        for (spec in profile.commands) {
            val params = spec.params.joinToString(", ") { p ->
                "${p.name}: ${p.type} (${p.min}…${p.max})" + (if (p.description.isNotEmpty()) " — ${p.description}" else "")
            }
            lines.add("| `${spec.name}` | 0x${hexByte(spec.code)} | ${cell(params)} | ${cell(spec.description)} |")
        }

        val replies = profile.commands.filter { it.reply.isNotEmpty() }
        if (replies.isNotEmpty()) {
            lines += listOf("", "## Разбор ответов (поле DATA)", "")
            for (spec in replies) {
                lines.add("- **${spec.name}**: " + spec.reply.joinToString(", ") { "`${it.name}` (${it.type})" })
            }
        }

        lines += listOf("", "## Коды подтверждения (ACK)", "", "| ACK | Значение |", "|---|---|")
        for ((code, text) in profile.acks.entries.sortedBy { it.key }) lines.add("| $code | ${cell(text)} |")

        val packet = profile.packet
        val link = profile.link
        val drive = profile.drive
        val mode = if (drive.mode == "speed_angle") "скорость + угол поворота" else "левый / правый борт"
        val wait = if (link.waitForReply) {
            "${link.replyTimeoutMs} мс, повторов: ${link.retries} через ${link.retryIntervalMs} мс"
        } else {
            "выключено"
        }
        lines += listOf(
            "",
            "## Пакет и связь",
            "",
            "- Синхрослово: `${hexBytes(packet.syncBytes)}`, адрес: ${packet.address}, " +
                "SQN по модулю ${packet.sqnModulo}, порядок байт: ${profile.byteOrder}",
            "- CRC: ${packet.crc.name} (poly 0x${hexByte(packet.crc.poly)}, init 0x${hexByte(packet.crc.init)}, " +
                "отражение ${if (packet.crc.refin) "да" else "нет"}); контроль \"123456789\" = 0x${hexByte(packet.crc.check)}",
            "- Скорость UART: ${link.baudrate} бод; ожидание ответа: $wait",
            "- Опрос связи: `${link.keepaliveCommand.ifEmpty { "—" }}` каждые ${link.keepalivePeriodMs} мс",
            "",
            "## Движение",
            "",
            "- Схема: $mode",
            "- При движении: ${drive.command.joinToString(", ") { "`$it`" }.ifEmpty { "—" }}",
            "- Стоп: ${drive.stop.joinToString(", ") { "`$it`" }.ifEmpty { "—" }}; тормоз в макросах: " +
                drive.brake.joinToString(", ") { "`$it`" }.ifEmpty { "—" },
            "- Максимумы: скорость ${drive.maxSpeed}, угол ${drive.maxAngle}",
            "- Команда движения — не чаще раза в ${drive.minIntervalMs} мс, повтор при езде каждые ${drive.resendMs} мс",
            "",
            "## Клавиши (внешняя клавиатура) и геймпад",
            "",
            "- Вперёд **${profile.keys.forward}**, назад **${profile.keys.backward}**, " +
                "влево **${profile.keys.left}**, вправо **${profile.keys.right}**, стоп **${profile.keys.stop}** и **Esc**",
            "- Геймпад: газ — ${profile.gamepad.throttle}, руль — ${profile.gamepad.steering}, " +
                "стоп — кнопка ${profile.gamepad.stopButton}",
        )

        lines += listOf("", "## Кнопки", "")
        if (profile.buttons.isNotEmpty()) {
            lines += listOf("| Кнопка | Команда | Клавиша |", "|---|---|---|")
            for (button in profile.buttons) {
                val command = button.command.joinToString("; ") { "`$it`" }
                lines.add("| ${cell(button.title)} | $command | ${cell(button.key)} |")
            }
        } else {
            lines.add("Кнопок нет — их можно добавить на вкладке «Пульт».")
        }
        return lines.joinToString("\n")
    }

    // ------------------------------------------------------------------ Markdown -> HTML

    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private val CODE = Regex("`([^`]+)`")
    private val BOLD = Regex("\\*\\*(.+?)\\*\\*")
    private val ITALIC = Regex("(?<![*\\w])\\*(?!\\s)(.+?)(?<!\\s)\\*(?![*\\w])")
    private val LINK = Regex("\\[([^\\]]+)]\\(([^)\\s]+)\\)")

    /** Inline markup: `code`, **bold**, *italic*, [links](url), a trailing double space as a line break. */
    fun inline(text: String): String {
        val codes = mutableListOf<String>()
        var s = CODE.replace(text) { m ->
            codes.add("<code>${escape(m.groupValues[1])}</code>")
            "\u0000${codes.size - 1}\u0000"
        }
        val hardBreak = s.endsWith("  ")
        s = escape(s.trimEnd())
        s = s.replace("\\|", "|")
        s = BOLD.replace(s) { "<b>${it.groupValues[1]}</b>" }
        s = ITALIC.replace(s) { "<i>${it.groupValues[1]}</i>" }
        s = LINK.replace(s) { m ->
            val url = m.groupValues[2]
            if (url.startsWith("http")) "<a href=\"$url\">${m.groupValues[1]}</a>" else m.groupValues[1]
        }
        s = Regex("\u0000(\\d+)\u0000").replace(s) { codes[it.groupValues[1].toInt()] }
        return if (hardBreak) "$s<br>" else s
    }

    private fun splitRow(line: String): List<String> {
        val body = line.trim().removePrefix("|").removeSuffix("|")
        val cells = mutableListOf<String>()
        val cur = StringBuilder()
        var i = 0
        var inCode = false
        while (i < body.length) {
            val c = body[i]
            if (c == '`') inCode = !inCode
            if (c == '\\' && body.getOrNull(i + 1) == '|') {
                cur.append("\\|")
                i += 2
                continue
            }
            if (c == '|' && !inCode) {
                cells.add(cur.toString().trim())
                cur.clear()
            } else {
                cur.append(c)
            }
            i++
        }
        cells.add(cur.toString().trim())
        return cells
    }

    fun markdownToHtml(markdown: String): String {
        val out = StringBuilder()
        val lines = markdown.replace("\r\n", "\n").split("\n")
        var i = 0
        val paragraph = mutableListOf<String>()
        val listStack = ArrayDeque<Pair<Int, String>>() // indent, tag

        fun flushParagraph() {
            if (paragraph.isNotEmpty()) {
                out.append("<p>").append(paragraph.joinToString(" ") { inline(it) }).append("</p>\n")
                paragraph.clear()
            }
        }

        fun closeLists(toIndent: Int = -1) {
            while (listStack.isNotEmpty() && listStack.last().first > toIndent) {
                out.append("</li></${listStack.removeLast().second}>\n")
            }
        }

        val bullet = Regex("^(\\s*)([-*+]|\\d+[.)])\\s+(.*)$")
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            when {
                trimmed.startsWith("```") -> {
                    flushParagraph()
                    closeLists()
                    val code = mutableListOf<String>()
                    i++
                    while (i < lines.size && !lines[i].trim().startsWith("```")) code.add(lines[i++])
                    out.append("<pre>").append(escape(code.joinToString("\n"))).append("</pre>\n")
                }
                trimmed.isEmpty() -> {
                    flushParagraph()
                    // A blank line inside a list is fine if the list goes on.
                    val next = lines.drop(i + 1).firstOrNull { it.isNotBlank() }
                    if (next == null || !bullet.matches(next)) closeLists()
                }
                trimmed.startsWith("#") -> {
                    flushParagraph()
                    closeLists()
                    val level = trimmed.takeWhile { it == '#' }.length.coerceAtMost(6)
                    out.append("<h$level>").append(inline(trimmed.drop(level).trim())).append("</h$level>\n")
                }
                trimmed.startsWith("|") && i + 1 < lines.size && Regex("^\\s*\\|?\\s*:?-{2,}.*$").matches(lines[i + 1]) -> {
                    flushParagraph()
                    closeLists()
                    out.append("<table>\n<tr>")
                    for (cell in splitRow(line)) out.append("<th>").append(inline(cell)).append("</th>")
                    out.append("</tr>\n")
                    i += 2
                    while (i < lines.size && lines[i].trim().startsWith("|")) {
                        out.append("<tr>")
                        for (cell in splitRow(lines[i])) out.append("<td>").append(inline(cell)).append("</td>")
                        out.append("</tr>\n")
                        i++
                    }
                    out.append("</table>\n")
                    continue
                }
                bullet.matches(line) -> {
                    flushParagraph()
                    val m = bullet.matchEntire(line)!!
                    val indent = m.groupValues[1].replace("\t", "    ").length
                    val tag = if (m.groupValues[2][0].isDigit()) "ol" else "ul"
                    if (listStack.isEmpty() || indent > listStack.last().first) {
                        out.append("<$tag><li>")
                        listStack.addLast(indent to tag)
                    } else {
                        closeLists(indent)
                        if (listStack.isEmpty()) {
                            out.append("<$tag><li>")
                            listStack.addLast(indent to tag)
                        } else {
                            out.append("</li><li>")
                        }
                    }
                    out.append(inline(m.groupValues[3]))
                }
                listStack.isNotEmpty() && line.startsWith(" ") -> out.append(" ").append(inline(trimmed))
                else -> {
                    closeLists()
                    paragraph.add(line)
                }
            }
            i++
        }
        flushParagraph()
        closeLists()
        return out.toString()
    }

    /** A complete page for a WebView. */
    fun page(markdown: String): String = """<!DOCTYPE html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<style>
body { font-family: sans-serif; font-size: 15px; line-height: 1.45; margin: 12px; color: #212121; }
h1 { font-size: 22px; } h2 { font-size: 18px; margin-top: 22px; } h3 { font-size: 16px; }
code { background: #eeeeee; padding: 0 3px; border-radius: 3px; font-size: 13px; }
pre { background: #eeeeee; padding: 8px; overflow-x: auto; font-size: 13px; }
table { border-collapse: collapse; margin: 8px 0; display: block; overflow-x: auto; }
th, td { border: 1px solid #cccccc; padding: 4px 6px; vertical-align: top; text-align: left; }
th { background: #f5f5f5; }
li { margin: 2px 0; }
</style></head><body>
${markdownToHtml(markdown)}
</body></html>"""
}
