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

    @Volatile internal var work = GenerationWork()
    private var disk: Properties? = null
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
        return synchronized(executorLock) {
            if (isShutdown) return@synchronized null
            backgroundExecutorOverride?.let { return@synchronized it }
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
        val batch = Batch()
        val entry = batch.lookup(feature, jarPath)
        batch.schedule()
        return entry?.bindings?.takeIf { entry.ready }
    }

    /** 全機能の初回参照をまとめ、非同期解決後に一度だけ保存と再評価を行う。 */
    fun prepare(
        features: Map<String, String> = InstallDexResolvers.ALL_FEATURES.associateWith(InstallDexResolvers::jarPathFor),
        onReady: (Set<String>) -> Unit,
    ) {
        val batch = Batch()
        features.forEach { (feature, path) -> batch.lookup(feature, path) }
        batch.schedule(onReady)
    }

    private class Batch {
        private val missing = linkedMapOf<String, String>()
        private val changes = linkedMapOf<String, CachedEntry>()

        fun lookup(feature: String, jarPath: String): CachedEntry? {
            val jar = File(jarPath).takeIf { it.isFile && it.canRead() } ?: return null
            val key = buildKey(feature, jar)
            memory[key]?.let { return it }
            if (key in inFlight) return null
            val remote = readRemote(key)
            val stored = readDisk(key)
            val entry = remote ?: stored
            if (entry != null) {
                memory[key] = entry
                if (entry != stored) changes[key] = entry
            } else if (inFlight.add(key)) missing[key] = feature
            return entry
        }

        fun schedule(onReady: ((Set<String>) -> Unit)? = null) {
            if (changes.isEmpty() && missing.isEmpty()) return
            val executor = backgroundExecutor()
            if (executor == null) {
                inFlight.removeAll(missing.keys)
                return
            }
            runCatching {
                executor.execute {
                    try {
                        work.run {
                            val ready = linkedSetOf<String>()
                            for ((key, feature) in missing) {
                                val entry = runCatching { providerInvoker(feature) }
                                    .onFailure { logWarn("DEXKIT_BG_RESOLVE_FAILED feature=$feature", it) }
                                    .getOrNull() ?: continue
                                memory[key] = entry
                                changes[key] = entry
                                if (entry.ready) ready.add(feature)
                            }
                            if (changes.isNotEmpty()) writeDisk(changes)
                            if (ready.isNotEmpty()) onReady?.invoke(ready)
                        }
                    } catch (error: Throwable) {
                        logWarn("DEXKIT_BG_RESOLVE_FAILED", error)
                    } finally {
                        inFlight.removeAll(missing.keys)
                    }
                }
            }.onFailure { error ->
                inFlight.removeAll(missing.keys)
                logWarn("DEXKIT_BG_SCHEDULE_FAILED", error)
            }
        }
    }

    /** system_server の CrashGuard 状態を非同期でアプリ側 Provider へ報告する。 */
    fun reportCrashGuardAsync(state: SystemServerCrashGuard.GuardState) {
        val executor = backgroundExecutor() ?: return
        runCatching {
            executor.execute {
                work.run {
                    val bundle = SystemServerCrashGuard.toReportBundle(state)
                    callProviderRawWithTimeout(DexKitProvider.METHOD_REPORT_GUARD, null, bundle)
                }
            }
        }.onFailure { error -> logWarn("CRASH_GUARD_REPORT_SCHEDULE_FAILED", error) }
    }

    private fun readRemote(key: String): CachedEntry? = runCatching {
        val raw = remotePrefs?.getString(key, null) ?: return@runCatching null
        decode(raw)
    }.getOrNull()

    internal fun acceptsReply(versionCode: Int, schemaVersion: Int): Boolean =
        versionCode == BuildConfig.VERSION_CODE && schemaVersion == SCHEMA_VERSION

    private fun callProviderWithTimeout(feature: String): CachedEntry? {
        val reply =
            callProviderRawWithTimeout(DexKitProvider.METHOD_RESOLVE, feature, null) ?: return null
        if (!acceptsReply(reply.getInt(DexKitProvider.KEY_VERSION_CODE, -1),
                reply.getInt(DexKitProvider.KEY_SCHEMA_VERSION, -1))) return null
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
                    // 待機側のタイムアウト後も Binder 呼び出しが戻るまで退役させない。
                    work.run {
                        val activityThread = Class.forName("android.app.ActivityThread")
                        val current =
                            activityThread.getDeclaredMethod("currentActivityThread").invoke(null)
                                ?: return@run null
                        val context =
                            activityThread.getDeclaredMethod("getSystemContext").invoke(current) as? Context
                                ?: return@run null
                        val client =
                            context.contentResolver.acquireUnstableContentProviderClient(DexKitProvider.URI)
                                ?: return@run null
                        try {
                            client.call(method, arg, extras)
                        } finally {
                            runCatching { client.close() }.onFailure { logWarn("DEXKIT_IPC_CLOSE_FAILED", it) }
                        }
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

    private fun diskProperties(): Properties {
        disk?.let { return it }
        val file = cacheFile
        val loaded = runCatching {
            Properties().apply {
                if (file.isFile && file.canRead()) FileInputStream(file).use { load(it) }
            }
        }.onFailure { logWarn("DEXKIT_DISK_READ_FAILED path=${file.path}", it) }
            .getOrElse { Properties() }
        disk = loaded
        return loaded
    }

    @Synchronized
    internal fun readDisk(key: String): CachedEntry? = diskProperties().getProperty(key)?.let(::decode)

    @Synchronized
    private fun writeDisk(changes: Map<String, CachedEntry>) {
        val file = cacheFile
        try {
            val previous = diskProperties()
            val props = Properties().apply { putAll(previous) }
            val features = changes.keys.mapTo(hashSetOf()) { it.substringBefore('|') }
            props.stringPropertyNames().filter { it.substringBefore('|') in features }.forEach(props::remove)
            if (props.size + changes.size > MAX_STORED_ENTRIES) props.clear()
            changes.forEach { (key, entry) -> props.setProperty(key, encode(entry.ready, entry.bindings)) }
            if (previous == props) return
            val parent = checkNotNull(file.absoluteFile.parentFile)
            if (!parent.exists()) parent.mkdirs()
            val temp = File.createTempFile("${file.name}.", ".tmp", parent)
            try {
                FileOutputStream(temp).use { out ->
                    props.store(out, "インストール最適化の DexKit キャッシュ")
                    out.flush()
                    out.fd.sync()
                }
                check(temp.renameTo(file))
                disk = props
                logDebug("DEXKIT_DISK_SAVED count=${changes.size}")
            } finally {
                if (temp.exists()) temp.delete()
            }
        } catch (error: Throwable) {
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
        work = GenerationWork()
        memory.clear()
        disk = null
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
