package net.ryuya_dev.installoptimization

import java.io.File
import java.util.Properties
import java.util.zip.ZipFile

internal object HotReloadModule {
    private const val MAX_METADATA_BYTES = 16 * 1024
    private const val MODERN_API = 101
    private const val HOT_RELOAD_API = 102

    fun matches(apk: File): Boolean = runCatching {
        ZipFile(apk).use { zip ->
            val bytes = zip.readMetadata("META-INF/xposed/module.prop") ?: return false
            val props = Properties().apply { load(bytes.inputStream()) }
            val targetApi = props.getProperty("targetApiVersion")?.trim()
                ?.takeWhile(Char::isDigit)?.toIntOrNull() ?: return false
            val auto = props.getProperty("autoHotReload")?.trim().toBoolean()
            if (targetApi < HOT_RELOAD_API && !(auto && targetApi >= MODERN_API)) return false
            val entryPoints = zip.readMetadata("META-INF/xposed/java_init.list") ?: return false
            entryPoints.toString(Charsets.UTF_8).lineSequence().map(String::trim)
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .take(2).count() == 1
        }
    }.getOrDefault(false)

    private fun ZipFile.readMetadata(name: String): ByteArray? {
        val entry = getEntry(name) ?: return null
        if (entry.size > MAX_METADATA_BYTES) return null
        return getInputStream(entry).use { input ->
            input.readNBytes(MAX_METADATA_BYTES + 1).takeIf { it.size <= MAX_METADATA_BYTES }
        }
    }
}
