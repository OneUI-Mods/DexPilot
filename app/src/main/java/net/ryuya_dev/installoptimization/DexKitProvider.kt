package net.ryuya_dev.installoptimization

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.util.Log
import java.io.File
import org.luckypray.dexkit.DexKitBridge

/**
 * モジュール自身のアプリプロセス上で services.jar / service-art.jar の機能別 DexKit 解析を実行し、
 * Device Protected Storage 永続キャッシュ付きで system_server へ解決結果を返す ContentProvider。
 *
 * system_server（Process.SYSTEM_UID）または自プロセス（Process.myUid()）以外の呼び出しは
 * SecurityException で拒否する。
 */
class DexKitProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        enforceCallerAuthorized()
        val ctx = context ?: return null
        return when (method) {
            METHOD_RESOLVE -> handleResolve(ctx, arg)
            METHOD_REPORT_GUARD -> handleReportGuard(ctx, extras)
            else -> null
        }
    }

    private fun handleResolve(ctx: Context, arg: String?): Bundle? {
        val feature = arg?.takeIf { it in InstallDexResolvers.ALL_FEATURES } ?: return null
        return when (val outcome = resolveOutcomeInAppProcess(ctx, feature)) {
            is ScanOutcome.Ready -> {
                val keys = ArrayList<String>(outcome.bindings.size)
                val values = ArrayList<String>(outcome.bindings.size)
                for ((k, v) in outcome.bindings) {
                    keys.add(k)
                    values.add(v)
                }
                Bundle().apply {
                    putBoolean(KEY_HIT, true)
                    putBoolean(KEY_DEFINITIVE, true)
                    putStringArrayList(KEY_KEYS, keys)
                    putStringArrayList(KEY_VALUES, values)
                }
            }
            ScanOutcome.Missing ->
                Bundle().apply {
                    putBoolean(KEY_HIT, false)
                    putBoolean(KEY_DEFINITIVE, true)
                }
            is ScanOutcome.Failed ->
                Bundle().apply {
                    putBoolean(KEY_HIT, false)
                    putBoolean(KEY_DEFINITIVE, false)
                }
        }.apply {
            putInt(KEY_VERSION_CODE, BuildConfig.VERSION_CODE)
            putInt(KEY_SCHEMA_VERSION, DexFeatureCache.SCHEMA_VERSION)
        }
    }

    private fun handleReportGuard(ctx: Context, extras: Bundle?): Bundle {
        if (extras != null) {
            val saved = saveGuardReport(
                prefs = guardStatusPrefs(ctx),
                pending = extras.getBoolean(KEY_GUARD_PENDING, true),
                blocked = extras.getBoolean(KEY_GUARD_BLOCKED, false),
                failures = extras.getInt(KEY_GUARD_FAILURES, 0),
                moduleVersion = extras.getInt(KEY_GUARD_MODULE_VERSION, 0),
                fingerprint = extras.getString(KEY_GUARD_FINGERPRINT).orEmpty(),
                resetEpoch = extras.getLong(KEY_GUARD_RESET_EPOCH, 0L),
            )
            if (saved) (ctx.applicationContext as? InstallOptimizationApplication)?.refreshCrashGuard()
        }
        return Bundle()
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    /** DexKit 解析の正規化された結果。一時例外と正常未一致を厳密に区別する。 */
    internal sealed interface ScanOutcome {
        data class Ready(val bindings: Map<String, String>) : ScanOutcome

        data object Missing : ScanOutcome

        data class Failed(val error: Throwable) : ScanOutcome
    }

    companion object {
        val URI: Uri
            get() = Uri.parse("content://${BuildConfig.APPLICATION_ID}.dexkit")

        const val METHOD_RESOLVE = "resolve"
        const val METHOD_REPORT_GUARD = "report_guard"
        const val KEY_VERSION_CODE = "versionCode"
        const val KEY_SCHEMA_VERSION = "schemaVersion"
        const val KEY_HIT = "hit"
        const val KEY_DEFINITIVE = "definitive"
        const val KEY_KEYS = "keys"
        const val KEY_VALUES = "values"

        const val KEY_GUARD_PENDING = "guard_pending"
        const val KEY_GUARD_BLOCKED = "guard_blocked"
        const val KEY_GUARD_FAILURES = "guard_failures"
        const val KEY_GUARD_MODULE_VERSION = "guard_module_version"
        const val KEY_GUARD_FINGERPRINT = "guard_fingerprint"
        const val KEY_GUARD_RESET_EPOCH = "guard_reset_epoch"

        const val PREF_GUARD_HAS_REPORT = "has_report"
        const val PREF_GUARD_PENDING = "pending"
        const val PREF_GUARD_BLOCKED = "blocked"
        const val PREF_GUARD_FAILURES = "failures"
        const val PREF_GUARD_MODULE_VERSION = "module_version"
        const val PREF_GUARD_FINGERPRINT = "fingerprint"
        const val PREF_GUARD_RESET_EPOCH = "reset_epoch"

        private const val PREFS_NAME = "dexkit_feature_cache"
        private const val GUARD_PREFS_NAME = "crash_guard_status"

        /** warmupAll と resolveInAppProcess の同時実行を排他制御する共通ロック。 */
        private val scanLock = Any()

        @Volatile private var nativeLoaded = false
        @Volatile internal var remoteCache: SharedPreferences? = null
            private set
        private var connection = 0L

        /** 切断後に完了した古いワーカーが、解放済みの接続を再登録するのを防ぐ。 */
        @Synchronized
        internal fun nextConnection(): Long {
            remoteCache = null
            return ++connection
        }

        @Synchronized
        internal fun attachRemote(generation: Long, prefs: SharedPreferences?): Boolean {
            if (generation != connection) return false
            remoteCache = prefs
            return true
        }

        @Synchronized
        private fun currentRemote(generation: Long): SharedPreferences? =
            remoteCache.takeIf { generation == connection }

        /** 呼び出し元 UID が system_server または自プロセス自身であるかを判定する。 */
        internal fun isAuthorizedCallerUid(callingUid: Int, myUid: Int): Boolean =
            callingUid == Process.SYSTEM_UID || callingUid == myUid

        internal fun enforceCallerAuthorized(
            callingUid: Int = Binder.getCallingUid(),
            myUid: Int = Process.myUid(),
            logDenied: (String) -> Unit = { message -> Log.w(TAG, message) },
        ) {
            if (!isAuthorizedCallerUid(callingUid, myUid)) {
                logDenied("DEXKIT_PROVIDER_DENIED callingUid=$callingUid myUid=$myUid")
                throw SecurityException("Unauthorized caller uid=$callingUid")
            }
        }

        /** Direct Boot 環境下でも安全に参照できる Device Protected Storage の SharedPreferences を返す。 */
        internal fun cachePrefs(context: Context): SharedPreferences =
            context
                .createDeviceProtectedStorageContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        /** CrashGuard の報告状態を保存する Device Protected Storage の SharedPreferences を返す。 */
        internal fun guardStatusPrefs(context: Context): SharedPreferences =
            context
                .createDeviceProtectedStorageContext()
                .getSharedPreferences(GUARD_PREFS_NAME, Context.MODE_PRIVATE)

        internal fun saveGuardReport(
            prefs: SharedPreferences,
            pending: Boolean,
            blocked: Boolean,
            failures: Int,
            moduleVersion: Int,
            fingerprint: String,
            resetEpoch: Long,
        ): Boolean =
            runCatching {
                prefs
                    .edit()
                    .putBoolean(PREF_GUARD_HAS_REPORT, true)
                    .putBoolean(PREF_GUARD_PENDING, pending)
                    .putBoolean(PREF_GUARD_BLOCKED, blocked)
                    .putInt(PREF_GUARD_FAILURES, failures)
                    .putInt(PREF_GUARD_MODULE_VERSION, moduleVersion)
                    .putString(PREF_GUARD_FINGERPRINT, fingerprint)
                    .putLong(PREF_GUARD_RESET_EPOCH, resetEpoch)
                    .commit()
            }.getOrDefault(false)

        private fun ensureNativeLoadedLocked() {
            if (nativeLoaded) return
            System.loadLibrary("dexkit")
            nativeLoaded = true
        }

        /** アプリプロセス内で指定機能を解決し、DE SharedPreferences と RemotePreferences に同期保存する。 */
        internal fun resolveInAppProcess(context: Context, feature: String): Map<String, String>? =
            (resolveOutcomeInAppProcess(context, feature) as? ScanOutcome.Ready)?.bindings

        internal fun resolveOutcomeInAppProcess(context: Context, feature: String): ScanOutcome {
            val jar =
                File(InstallDexResolvers.jarPathFor(feature)).takeIf { it.isFile && it.canRead() }
                    ?: return ScanOutcome.Failed(
                        IllegalStateException("Target JAR is not readable for $feature"),
                    )
            val prefs = cachePrefs(context)
            return resolveWithStore(
                feature = feature,
                jar = jar,
                prefs = prefs,
                remotePrefsProvider = { remoteCache },
                scanner = { target -> scanSingleWithNative(jar, target) },
            )
        }

        /** モジュール起動時に全 7 機能を JAR ごとに 1 回のスキャンで事前解決し、RemotePreferences へ同期する。 */
        internal fun warmupAll(context: Context, generation: Long) {
            val prefs = cachePrefs(context)
            val byJar = InstallDexResolvers.ALL_FEATURES.groupBy(InstallDexResolvers::jarPathFor)
            synchronized(scanLock) {
                val entries = linkedMapOf<String, String>()
                for ((jarPath, features) in byJar) {
                    val jar = File(jarPath).takeIf { it.isFile && it.canRead() } ?: continue
                    warmupWithStore(features, jar, prefs, { null },
                        batchScanner = { missing -> scanBatchWithNative(jar, missing) },
                        collect = { entries.putAll(it) })
                }
                mirrorToRemote(currentRemote(generation), entries)
            }
        }

        /** 共通ロック下で単一機能を解決・永続化する（テストから直接検証可能なコア実装）。 */
        internal fun resolveWithStore(
            feature: String,
            jar: File,
            prefs: SharedPreferences,
            remotePrefsProvider: () -> SharedPreferences?,
            scanner: (String) -> ScanOutcome,
            logInfo: (String) -> Unit = { message -> Log.i(TAG, message) },
            logWarn: (String) -> Unit = { message -> Log.w(TAG, message) },
        ): ScanOutcome =
            synchronized(scanLock) {
                val key = DexFeatureCache.buildKey(feature, jar)
                prefs.getString(key, null)?.let { raw ->
                    DexFeatureCache.decode(raw)?.let { entry ->
                        mirrorToRemote(remotePrefsProvider(), mapOf(key to raw))
                        return@synchronized if (entry.ready && entry.bindings.isNotEmpty()) {
                            ScanOutcome.Ready(entry.bindings)
                        } else {
                            ScanOutcome.Missing
                        }
                    }
                }

                val outcome = scanner(feature)
                encodeOutcome(outcome, feature, logInfo, logWarn)?.let { raw ->
                    val entries = mapOf(key to raw)
                    saveEntries(prefs, entries)
                    mirrorToRemote(remotePrefsProvider(), entries)
                }
                outcome
            }

        /** 共通ロック下で未解決機能をまとめて解決・永続化する（テストから直接検証可能なコア実装）。 */
        internal fun warmupWithStore(
            features: Collection<String>,
            jar: File,
            prefs: SharedPreferences,
            remotePrefsProvider: () -> SharedPreferences?,
            batchScanner: (List<String>) -> Map<String, ScanOutcome>,
            logInfo: (String) -> Unit = { message -> Log.i(TAG, message) },
            logWarn: (String) -> Unit = { message -> Log.w(TAG, message) },
            collect: ((Map<String, String>) -> Unit)? = null,
        ) {
            synchronized(scanLock) {
                val entries = linkedMapOf<String, String>()
                val keys = features.associateWith { DexFeatureCache.buildKey(it, jar) }
                val missing = features.filter { feature ->
                    val key = keys.getValue(feature)
                    val cached = prefs.getString(key, null)
                    if (cached != null && DexFeatureCache.decode(cached) != null) {
                        entries[key] = cached
                        false
                    } else true
                }
                if (missing.isNotEmpty()) {
                    val outcomes = batchScanner(missing)
                    val scanned = linkedMapOf<String, String>()
                    for (feature in missing) {
                        val outcome = outcomes[feature] ?: continue
                        val raw = encodeOutcome(outcome, feature, logInfo, logWarn) ?: continue
                        scanned[keys.getValue(feature)] = raw
                    }
                    saveEntries(prefs, scanned)
                    entries.putAll(scanned)
                }
                if (collect != null) collect(entries) else mirrorToRemote(remotePrefsProvider(), entries)
            }
        }

        private fun encodeOutcome(
            outcome: ScanOutcome,
            feature: String,
            logInfo: (String) -> Unit,
            logWarn: (String) -> Unit,
        ): String? {
            if (outcome is ScanOutcome.Failed) {
                // 一時的な解析失敗は未一致として保存しない。
                logWarn("DEXKIT_RESOLVE_FAILED feature=$feature ${outcome.error}")
                return null
            }
            val bindings = (outcome as? ScanOutcome.Ready)?.bindings.orEmpty()
            logInfo("DEXKIT_RESOLVED feature=$feature bindings=${bindings.size}")
            return DexFeatureCache.encode(outcome is ScanOutcome.Ready, bindings)
        }

        private fun scanSingleWithNative(jar: File, feature: String): ScanOutcome =
            try {
                ensureNativeLoadedLocked()
                DexKitBridge.create(jar.path).use { bridge ->
                    bridge.setThreadNum(2)
                    val found = InstallDexResolvers.scanFeature(feature, bridge)
                    if (!found.isNullOrEmpty()) ScanOutcome.Ready(found) else ScanOutcome.Missing
                }
            } catch (error: Throwable) {
                ScanOutcome.Failed(error)
            }

        private fun scanBatchWithNative(
            jar: File,
            features: List<String>,
        ): Map<String, ScanOutcome> =
            try {
                ensureNativeLoadedLocked()
                DexKitBridge.create(jar.path).use { bridge ->
                    bridge.setThreadNum(2)
                    val results = LinkedHashMap<String, ScanOutcome>(features.size)
                    for (feature in features) {
                        results[feature] =
                            try {
                                val found = InstallDexResolvers.scanFeature(feature, bridge)
                                if (!found.isNullOrEmpty()) {
                                    ScanOutcome.Ready(found)
                                } else {
                                    ScanOutcome.Missing
                                }
                            } catch (error: Throwable) {
                                ScanOutcome.Failed(error)
                            }
                    }
                    results
                }
            } catch (error: Throwable) {
                features.associateWith { ScanOutcome.Failed(error) }
            }

        /** 同一機能の古い世代の削除と新しい値の追加を一度の書き込みにまとめる。 */
        private fun saveEntries(prefs: SharedPreferences, entries: Map<String, String>) {
            if (entries.isEmpty()) return
            val current = prefs.all
            val features = entries.keys.mapTo(hashSetOf()) { it.substringBefore('|') }
            val stale = current.keys.filter { it !in entries && '|' in it && it.substringBefore('|') in features }
            val changed = entries.filter { (key, value) -> current[key] != value }
            if (changed.isEmpty() && stale.isEmpty()) return
            val edit = prefs.edit()
            stale.forEach(edit::remove)
            changed.forEach { (key, value) -> edit.putString(key, value) }
            edit.commit()
        }

        private fun mirrorToRemote(remote: SharedPreferences?, entries: Map<String, String>) {
            if (remote != null) runCatching { saveEntries(remote, entries) }
                .onFailure { Log.w(TAG, "DexKit のリモートキャッシュを更新できません", it) }
        }
    }
}
