package com.rccar.controller.runtime

import com.rccar.controller.core.hexBytes
import java.io.File
import java.io.IOException
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Writes every log entry of a run to a CSV file (rc_controller/runtime/session_log.py).
 *
 * The protocol asks for all exchange data to be handed to the developer when something goes
 * wrong, so this is on by default. The file uses ';' and a BOM so that Excel with Russian
 * regional settings opens it correctly.
 */
object SessionCsv {
    val DIRECTIONS = mapOf("tx" to "→", "rx" to "←", "event" to "•")
    val HEADER = listOf("время", "направление", "источник", "тип", "SQN", "содержание", "байты", "статус", "RTT, мс")

    fun row(entry: LogEntry): List<String> = listOf(
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(entry.time)),
        DIRECTIONS[entry.direction] ?: entry.direction,
        entry.source,
        entry.kind,
        entry.sqn?.toString() ?: "",
        entry.text,
        hexBytes(entry.data),
        entry.status,
        entry.rttMs?.let { "%.1f".format(Locale.US, it).replace(".", ",") } ?: "",
    )

    /** One CSV line the way Python's csv module writes it with delimiter ';'. */
    fun line(cells: List<String>): String = cells.joinToString(";") { cell ->
        if (cell.any { it == ';' || it == '"' || it == '\n' || it == '\r' }) "\"" + cell.replace("\"", "\"\"") + "\"" else cell
    } + "\r\n"

    fun write(writer: Writer, entries: List<LogEntry>) {
        writer.write("﻿")
        writer.write(line(HEADER))
        for (entry in entries) writer.write(line(row(entry)))
        writer.flush()
    }
}

class SessionLogger(private val directory: File) {
    var enabled = true
    var file: File? = null
        private set
    private var writer: Writer? = null

    fun write(entry: LogEntry) {
        if (!enabled) return
        if (writer == null) {
            try {
                directory.mkdirs()
                val name = "session_${SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())}.csv"
                val f = File(directory, name)
                val w = f.outputStream().bufferedWriter(Charsets.UTF_8)
                w.write("﻿")
                w.write(SessionCsv.line(SessionCsv.HEADER))
                file = f
                writer = w
            } catch (e: IOException) {
                enabled = false // read-only storage etc.; the in-app log still works
                return
            }
        }
        try {
            writer?.write(SessionCsv.line(SessionCsv.row(entry)))
            writer?.flush()
        } catch (e: IOException) {
            enabled = false
        }
    }

    fun close() {
        try {
            writer?.close()
        } catch (e: IOException) {
        }
        writer = null
    }
}
