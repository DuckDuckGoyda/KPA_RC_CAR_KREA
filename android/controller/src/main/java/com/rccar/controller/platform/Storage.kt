package com.rccar.controller.platform

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.io.IOException

/**
 * Where things live on the phone (rc_controller/paths.py).
 *
 * The app's own folder on shared storage (Android/data/com.rccar.controller/files) holds editable
 * profiles, macros and session logs; it is reachable from a PC over USB. The bundled defaults in
 * assets (the PC program's resources folder) are copied there on first start, never over user edits.
 */
class Storage(context: Context) {
    private val app = context.applicationContext
    val home: File = app.getExternalFilesDir(null) ?: app.filesDir
    val profilesDir = File(home, "profiles")
    val macrosDir = File(home, "macros")
    val logsDir = File(home, "logs")
    val settings: SharedPreferences = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun seed() {
        for ((asset, dir) in listOf("profiles" to profilesDir, "macros" to macrosDir)) {
            dir.mkdirs()
            for (name in assetNames(asset)) {
                val target = File(dir, name)
                if (target.exists()) continue
                try {
                    target.writeBytes(app.assets.open("$asset/$name").use { it.readBytes() })
                } catch (e: IOException) {
                    // read-only or full storage: the bundled profile is still used as a fallback
                }
            }
        }
    }

    fun assetNames(folder: String): List<String> =
        (try { app.assets.list(folder)?.toList() } catch (e: IOException) { null }).orEmpty().sorted()

    fun assetText(path: String): String = app.assets.open(path).use { it.readBytes().toString(Charsets.UTF_8) }.removePrefix("﻿")

    fun profileFiles(): List<File> =
        profilesDir.listFiles { f -> f.isFile && f.name.endsWith(".toml", ignoreCase = true) }.orEmpty().sortedBy { it.name.lowercase() }

    fun macroFiles(): List<File> =
        macrosDir.listFiles { f -> f.isFile && f.name.endsWith(".txt", ignoreCase = true) }.orEmpty().sortedBy { it.nameWithoutExtension.lowercase() }

    fun logFiles(): List<File> =
        logsDir.listFiles { f -> f.isFile && f.name.endsWith(".csv", ignoreCase = true) }.orEmpty().sortedByDescending { it.name }

    companion object {
        const val BUNDLED_PROFILE = "profiles/default.toml"
        const val BUNDLED_PROFILE_SOURCE = "встроенный default.toml"
        private val BAD_FILENAME = Regex("[\\\\/:*?\"<>|]")

        /** Why [name] can't be a file name, or null. */
        fun fileNameProblem(name: String): String? = when {
            name.isBlank() -> "Введите название."
            BAD_FILENAME.containsMatchIn(name) -> "В названии нельзя использовать \\ / : * ? \" < > |"
            name.startsWith(".") -> "Название не может начинаться с точки."
            else -> null
        }
    }
}
