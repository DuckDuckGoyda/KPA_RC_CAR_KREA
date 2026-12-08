package com.rccar.controller

import com.rccar.controller.core.Profile
import com.rccar.controller.core.Toml
import com.rccar.controller.core.loadProfile
import java.io.File

/** The PC app's resources folder is the single source of the profile and macros (also bundled into the APK). */
object TestSupport {
    val resources: File by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, "rc_controller/resources")
            if (File(candidate, "profiles/default.toml").isFile) return@lazy candidate
            dir = dir.parentFile
        }
        error("rc_controller/resources not found above ${System.getProperty("user.dir")}")
    }

    /** The phone's own help pages (assets/help_android), sorted as the help dialog lists them. */
    val androidHelpPages: List<File> by lazy {
        val root = resources.parentFile?.parentFile ?: error("repository root not found above $resources")
        val folder = File(root, "android/controller/src/main/assets/help_android")
        folder.listFiles { f -> f.isFile && f.name.endsWith(".md") }.orEmpty().sortedBy { it.name }
    }

    val defaultProfileFile: File get() = File(resources, "profiles/default.toml")

    val profile: Profile by lazy { loadProfile(defaultProfileFile) }

    /** A fresh, mutable copy of the default profile's TOML data. */
    fun defaultData(): MutableMap<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        return deepCopy(Toml.parse(defaultProfileFile.readText())) as MutableMap<String, Any?>
    }

    private fun deepCopy(value: Any?): Any? = when (value) {
        is Map<*, *> -> LinkedHashMap<String, Any?>().also { copy -> value.forEach { (k, v) -> copy[k as String] = deepCopy(v) } }
        is List<*> -> value.mapTo(ArrayList()) { deepCopy(it) }
        else -> value
    }

    @Suppress("UNCHECKED_CAST")
    fun MutableMap<String, Any?>.table(key: String) = this[key] as MutableMap<String, Any?>

    @Suppress("UNCHECKED_CAST")
    fun MutableMap<String, Any?>.tables(key: String) = this[key] as MutableList<MutableMap<String, Any?>>

    fun hex(text: String): ByteArray = text.split(" ").filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()

    fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
}
