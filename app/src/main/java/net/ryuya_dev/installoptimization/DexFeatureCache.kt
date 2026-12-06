package net.ryuya_dev.installoptimization

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/**
 * system_server 側で機能別 DexKit 解決結果を取得・永続キャッシュするヘルパー。
 * RemotePreferences → /data/system ディスクキャッシュ → モジュール DexKitProvider IPC の順で解決する。
 */
internal object DexFeatureCache {
    const val SERVICES_JAR = "/system/framework/services.jar"
    const val SERVICE_ART_JAR = "/apex/com.android.art/javalib/service-art.jar"
    const val REMOTE_GROUP = "dexkit_cache"
    private const val CACHE_FILE = "/data/system/installoptimization_dexkit.properties"
    private const val STATE_READY = "ready"
    private const val STATE_MISSING = "missing"
    private const val MAX_STORED_ENTRIES = 64

    internal data class CachedEntry(val ready: Boolean, val bindings: Map<String, String>)

    private val memory = ConcurrentHashMap<String, CachedEntry>()
    @Volatile private var remotePrefs: SharedPreferences? = null

    /** system_server 側から参照する RemotePreferences を設定する。 */
    fun configureRemote(prefs: SharedPreferences?) {
        remotePrefs = prefs
    }

    internal fun buildKey(feature: String, jar: File): String =
        "$feature|${BuildConfig.VERSION_CODE}|${jar.length()}|${jar.lastModified()}|${jar.path}"

    /** 機能単位でキャッシュまたはモジュール側 DexKitProvider からバインディングを取得する。 */
    fun resolve(feature: String, jarPath: String = SERVICES_JAR): Map<String, String>? {
        val jar = File(jarPath).takeIf { it.isFile && it.canRead() } ?: return null
        val key = buildKey(feature, jar)

        memory[key]?.let { cached ->
            return cached.bindings.takeIf { cached.ready }
        }
        readRemote(key)?.let { entry ->
            memory[key] = entry
            writeDisk(key, entry)
            return entry.bindings.takeIf { entry.ready }
        }
        readDisk(key)?.let { entry ->
            memory[key] = entry
            return entry.bindings.takeIf { entry.ready }
        }
        callProvider(feature)?.let { entry ->
            memory[key] = entry
            writeDisk(key, entry)
            return entry.bindings.takeIf { entry.ready }
        }
        return null
    }

    private fun readRemote(key: String): CachedEntry? = runCatching {
        val raw = remotePrefs?.getString(key, null) ?: return@runCatching null
        decode(raw)
    }.getOrNull()

    private fun callProvider(feature: String): CachedEntry? = runCatching {
        val activityThread = Class.forName("android.app.ActivityThread")
        val current = activityThread.getDeclaredMethod("currentActivityThread").invoke(null)
            ?: return@runCatching null
        val context = activityThread.getDeclaredMethod("getSystemContext").invoke(current) as? Context
            ?: return@runCatching null
        val reply = context.contentResolver.call(
            DexKitProvider.URI,
            DexKitProvider.METHOD_RESOLVE,
            feature,
            null,
        ) ?: return@runCatching null
        if (!reply.getBoolean(DexKitProvider.KEY_HIT, false)) return@runCatching null
        val keys = reply.getStringArrayList(DexKitProvider.KEY_KEYS).orEmpty()
        val values = reply.getStringArrayList(DexKitProvider.KEY_VALUES).orEmpty()
        if (keys.size != values.size || keys.isEmpty()) return@runCatching null
        val map = LinkedHashMap<String, String>(keys.size)
        for (i in keys.indices) map[keys[i]] = values[i]
        Log.i(TAG, "DEXKIT_IPC_RESOLVED feature=$feature bindings=${map.size}")
        CachedEntry(ready = true, bindings = map)
    }.onFailure { error ->
        Log.d(TAG, "DEXKIT_IPC_DEFERRED feature=$feature ${error.javaClass.simpleName}: ${error.message}")
    }.getOrNull()

    @Synchronized
    private fun readDisk(key: String): CachedEntry? = runCatching {
        val file = File(CACHE_FILE)
        if (!file.isFile || !file.canRead()) return@runCatching null
        val props = Properties()
        FileInputStream(file).use { props.load(it) }
        val raw = props.getProperty(key) ?: return@runCatching null
        decode(raw)
    }.getOrNull()

    @Synchronized
    private fun writeDisk(key: String, entry: CachedEntry) {
        runCatching {
            val file = File(CACHE_FILE)
            val props = Properties()
            if (file.isFile && file.canRead()) {
                runCatching { FileInputStream(file).use { props.load(it) } }
            }
            val prefix = key.substringBefore('|') + "|"
            props.stringPropertyNames().filter { it != key && it.startsWith(prefix) }.forEach {
                props.remove(it)
            }
            if (props.size >= MAX_STORED_ENTRIES) props.clear()
            props.setProperty(key, encode(entry.ready, entry.bindings))
            val temp = File("$CACHE_FILE.tmp")
            FileOutputStream(temp).use { props.store(it, "InstallOptimization DexKit Cache") }
            if (!temp.renameTo(file)) temp.delete()
        }
    }

    internal fun encode(ready: Boolean, bindings: Map<String, String>): String = buildString {
        append(if (ready) STATE_READY else STATE_MISSING)
        for ((k, v) in bindings) append('\n').append(k).append('=').append(v)
    }

    internal fun decode(raw: String): CachedEntry? {
        val lines = raw.split('\n')
        val state = lines.firstOrNull()?.takeIf { it == STATE_READY || it == STATE_MISSING } ?: return null
        val bindings = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val sep = line.indexOf('=')
            if (sep <= 0) continue
            bindings[line.substring(0, sep)] = line.substring(sep + 1)
        }
        return CachedEntry(ready = state == STATE_READY, bindings = bindings)
    }
}
