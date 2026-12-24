package net.ryuya_dev.installoptimization

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * system_server 側で機能別 DexKit 解決結果を取得・永続キャッシュするヘルパー。
 *
 * 起動・ホットリロードスレッドではメモリ → RemotePreferences → /data/system ディスクキャッシュのみを
 * 同期参照し、キャッシュミス時はバックグラウンド専用ワーカー（acquireUnstableContentProviderClient＋
 * タイムアウト付き）で非同期に IPC 解決とディスク保存を実行する。
 */
internal object DexFeatureCache {
    const val SERVICES_JAR = "/system/framework/services.jar"
    const val SERVICE_ART_JAR = "/apex/com.android.art/javalib/service-art.jar"
    const val REMOTE_GROUP = "dexkit_cache"
    const val SCHEMA_VERSION = 2
    private const val CACHE_FILE = "/data/system/installoptimization_dexkit.properties"
    private const val STATE_READY = "ready"
    private const val STATE_MISSING = "missing"
    private const val MAX_STORED_ENTRIES = 64
    private const val IPC_TIMEOUT_MS = 15_000L

    internal data class CachedEntry(val ready: Boolean, val bindings: Map<String, String>)

    private val memory = ConcurrentHashMap<String, CachedEntry>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var remotePrefs: SharedPreferences? = null

    /** ユニットテスト差し替え用の依存定義。通常運用時は既定値が使用される。 */
    @Volatile internal var cacheFile: File = File(CACHE_FILE)
    @Volatile internal var fingerprintProvider: () -> String = { currentFingerprint() }
    @Volatile
    internal var logWarn: (String, Throwable?) -> Unit = { message, error ->
        if (error != null) Log.w(TAG, message, error) else Log.w(TAG, message)
    }
    @Volatile internal var logInfo: (String) -> Unit = { message -> Log.i(TAG, message) }
    @Volatile internal var logDebug: (String) -> Unit = { message -> Log.d(TAG, message) }
    @Volatile internal var providerInvoker: (String) -> CachedEntry? = ::callProviderWithTimeout
    @Volatile internal var backgroundExecutorOverride: Executor? = null

    private val executorLock = Any()
    private var defaultBackgroundExecutor: ThreadPoolExecutor? = null
    private var ipcExecutor: ExecutorService? = null
    private var isShutdown = false

    internal fun createDefaultBackgroundExecutor(): ThreadPoolExecutor =
        ThreadPoolExecutor(1, 1, 20L, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
            Thread(task, "DexPilotDexCache").apply { isDaemon = true }
        }.apply {
            allowCoreThreadTimeOut(true)
        }

    private fun backgroundExecutor(): Executor? {
        backgroundExecutorOverride?.let { return it }
        return synchronized(executorLock) {
            if (isShutdown) return@synchronized null
            defaultBackgroundExecutor ?: createDefaultBackgroundExecutor().also { defaultBackgroundExecutor = it }
        }
    }

    internal fun ipcExecutorOrNull(): ExecutorService? = synchronized(executorLock) {
        if (isShutdown) return@synchronized null
        ipcExecutor ?: Executors.newCachedThreadPool { task ->
            Thread(task, "DexPilotDexIpc").apply { isDaemon = true }
        }.also { ipcExecutor = it }
    }

    internal fun currentBackgroundExecutorForTest(): ThreadPoolExecutor? =
        synchronized(executorLock) { defaultBackgroundExecutor }

    /** ホットリロード受理時に旧世代のワーカーとリモート設定への参照を解放する。 */
    fun shutdown() {
        releaseExecutors(shutdown = true)
    }

    private fun releaseExecutors(shutdown: Boolean) {
        val (background, ipc) = synchronized(executorLock) {
            isShutdown = shutdown
            val executors = defaultBackgroundExecutor to ipcExecutor
            defaultBackgroundExecutor = null
            ipcExecutor = null
            backgroundExecutorOverride = null
            remotePrefs = null
            // キューから破棄される未実行タスクは自身の終了処理でキーを外せない。
            inFlight.clear()
            executors
        }
        try {
            background?.shutdownNow()
        } finally {
            ipc?.shutdownNow()
        }
    }

    /** system_server 側から参照する RemotePreferences を設定する。 */
    fun configureRemote(prefs: SharedPreferences?) {
        synchronized(executorLock) {
            if (!isShutdown) remotePrefs = prefs
        }
    }

    internal fun currentFingerprint(): String =
        runCatching { Build.FINGERPRINT }.getOrNull().orEmpty()

    internal fun buildKey(
        feature: String,
        jar: File,
        moduleVersion: Int = BuildConfig.VERSION_CODE,
        fingerprint: String = fingerprintProvider(),
        schemaVersion: Int = SCHEMA_VERSION,
    ): String =
        "$feature|s$schemaVersion|$moduleVersion|$fingerprint|${jar.length()}|${jar.lastModified()}|${jar.path}"

    /**
     * 機能単位でキャッシュを同期参照する。
     *
     * メモリ・RemotePreferences・ディスクのいずれにもヒットしない場合は同期 IPC を行わず、
     * バックグラウンド専用ワーカーでの非同期解決を予約して即座に null を返す。
     */
    fun resolve(feature: String, jarPath: String = SERVICES_JAR): Map<String, String>? {
        val jar = File(jarPath).takeIf { it.isFile && it.canRead() } ?: return null
        val key = buildKey(feature, jar)

        memory[key]?.let { cached ->
            return cached.bindings.takeIf { cached.ready }
        }
        readRemote(key)?.let { entry ->
            memory[key] = entry
            scheduleDiskWrite(key, entry)
            return entry.bindings.takeIf { entry.ready }
        }
        readDisk(key)?.let { entry ->
            memory[key] = entry
            return entry.bindings.takeIf { entry.ready }
        }
        scheduleBackgroundResolve(feature, key)
        return null
    }

    /** キャッシュミス時にバックグラウンド専用ワーカーで IPC 解決とディスク保存を実行する。 */
    private fun scheduleBackgroundResolve(feature: String, key: String) {
        val executor = backgroundExecutor() ?: return
        if (!inFlight.add(key)) return
        runCatching {
            executor.execute {
                try {
                    val entry = providerInvoker(feature)
                    if (entry != null) {
                        memory[key] = entry
                        writeDisk(key, entry)
                    }
                } catch (error: Throwable) {
                    logWarn("DEXKIT_BG_RESOLVE_FAILED feature=$feature", error)
                } finally {
                    inFlight.remove(key)
                }
            }
        }.onFailure { error ->
            inFlight.remove(key)
            logWarn("DEXKIT_BG_SCHEDULE_FAILED feature=$feature", error)
        }
    }

    private fun scheduleDiskWrite(key: String, entry: CachedEntry) {
        val executor = backgroundExecutor() ?: return
        runCatching { executor.execute { writeDisk(key, entry) } }
            .onFailure { error -> logWarn("DEXKIT_DISK_SCHEDULE_FAILED key=$key", error) }
    }

    /** system_server の CrashGuard 状態を非同期でアプリ側 Provider へ報告する。 */
    fun reportCrashGuardAsync(state: SystemServerCrashGuard.GuardState) {
        val executor = backgroundExecutor() ?: return
        runCatching {
            executor.execute {
                val bundle = SystemServerCrashGuard.toReportBundle(state)
                callProviderRawWithTimeout(DexKitProvider.METHOD_REPORT_GUARD, null, bundle)
            }
        }.onFailure { error -> logWarn("CRASH_GUARD_REPORT_SCHEDULE_FAILED", error) }
    }

    private fun readRemote(key: String): CachedEntry? = runCatching {
        val raw = remotePrefs?.getString(key, null) ?: return@runCatching null
        decode(raw)
    }.getOrNull()

    private fun callProviderWithTimeout(feature: String): CachedEntry? {
        val reply =
            callProviderRawWithTimeout(DexKitProvider.METHOD_RESOLVE, feature, null) ?: return null
        val hit = reply.getBoolean(DexKitProvider.KEY_HIT, false)
        if (!hit) {
            val definitive = reply.getBoolean(DexKitProvider.KEY_DEFINITIVE, false)
            return if (definitive) CachedEntry(ready = false, bindings = emptyMap()) else null
        }
        val keys = reply.getStringArrayList(DexKitProvider.KEY_KEYS).orEmpty()
        val values = reply.getStringArrayList(DexKitProvider.KEY_VALUES).orEmpty()
        if (keys.size != values.size || keys.isEmpty()) return null
        val map = LinkedHashMap<String, String>(keys.size)
        for (i in keys.indices) map[keys[i]] = values[i]
        logInfo("DEXKIT_IPC_RESOLVED feature=$feature bindings=${map.size}")
        return CachedEntry(ready = true, bindings = map)
    }

    private fun callProviderRawWithTimeout(method: String, arg: String?, extras: Bundle?): Bundle? {
        val executor = ipcExecutorOrNull() ?: return null
        val future = try {
            executor.submit(
                Callable<Bundle?> {
                    val activityThread = Class.forName("android.app.ActivityThread")
                    val current =
                        activityThread.getDeclaredMethod("currentActivityThread").invoke(null)
                            ?: return@Callable null
                    val context =
                        activityThread.getDeclaredMethod("getSystemContext").invoke(current) as? Context
                            ?: return@Callable null
                    val client =
                        context.contentResolver.acquireUnstableContentProviderClient(DexKitProvider.URI)
                            ?: return@Callable null
                    try {
                        client.call(method, arg, extras)
                    } finally {
                        runCatching { client.close() }
                    }
                },
            )
        } catch (_: RejectedExecutionException) {
            // 実行先の取得と投入の間に旧世代が停止された。
            return null
        }
        return try {
            future.get(IPC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (error: TimeoutException) {
            future.cancel(true)
            logWarn("DEXKIT_IPC_TIMEOUT method=$method arg=$arg timeoutMs=$IPC_TIMEOUT_MS", error)
            null
        } catch (error: Throwable) {
            val cause = error.cause ?: error
            logDebug("DEXKIT_IPC_DEFERRED method=$method arg=$arg ${cause.javaClass.simpleName}: ${cause.message}")
            null
        }
    }

    @Synchronized
    internal fun readDisk(key: String): CachedEntry? = runCatching {
        val file = cacheFile
        if (!file.isFile || !file.canRead()) return@runCatching null
        val props = Properties()
        FileInputStream(file).use { props.load(it) }
        val raw = props.getProperty(key) ?: return@runCatching null
        decode(raw)
    }.onFailure { error ->
        logWarn("DEXKIT_DISK_READ_FAILED path=${cacheFile.path}", error)
    }.getOrNull()

    @Synchronized
    internal fun writeDisk(key: String, entry: CachedEntry) {
        val file = cacheFile
        val temp = File("${file.path}.tmp")
        try {
            file.parentFile?.let { parent -> if (!parent.exists()) parent.mkdirs() }
            val props = Properties()
            if (file.isFile && file.canRead()) {
                runCatching { FileInputStream(file).use { props.load(it) } }
                    .onFailure { error -> logWarn("DEXKIT_DISK_LOAD_EXISTING_FAILED path=${file.path}", error) }
            }
            val prefix = key.substringBefore('|') + "|"
            props.stringPropertyNames().filter { it != key && it.startsWith(prefix) }.forEach {
                props.remove(it)
            }
            if (props.size >= MAX_STORED_ENTRIES) props.clear()
            props.setProperty(key, encode(entry.ready, entry.bindings))
            FileOutputStream(temp).use { out ->
                props.store(out, "InstallOptimization DexKit Cache")
                out.flush()
                out.fd.sync()
            }
            if (!temp.renameTo(file)) {
                temp.delete()
                logWarn("DEXKIT_DISK_RENAME_FAILED path=${file.path}", null)
            }
        } catch (error: Throwable) {
            runCatching { if (temp.exists()) temp.delete() }
            logWarn("DEXKIT_DISK_WRITE_FAILED path=${file.path}", error)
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

    /** ユニットテスト用に内部状態を初期化する。 */
    internal fun resetForTest() {
        releaseExecutors(shutdown = false)
        memory.clear()
        cacheFile = File(CACHE_FILE)
        fingerprintProvider = { currentFingerprint() }
        logWarn = { message, error ->
            if (error != null) Log.w(TAG, message, error) else Log.w(TAG, message)
        }
        logInfo = { message -> Log.i(TAG, message) }
        logDebug = { message -> Log.d(TAG, message) }
        providerInvoker = ::callProviderWithTimeout
    }
}
