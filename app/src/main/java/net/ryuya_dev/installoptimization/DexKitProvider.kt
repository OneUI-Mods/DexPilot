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
        }
    }

    private fun handleReportGuard(ctx: Context, extras: Bundle?): Bundle {
        if (extras != null) {
            saveGuardReport(
                prefs = guardStatusPrefs(ctx),
                blocked = extras.getBoolean(KEY_GUARD_BLOCKED, false),
                failures = extras.getInt(KEY_GUARD_FAILURES, 0),
                moduleVersion = extras.getInt(KEY_GUARD_MODULE_VERSION, 0),
                fingerprint = extras.getString(KEY_GUARD_FINGERPRINT).orEmpty(),
                resetEpoch = extras.getLong(KEY_GUARD_RESET_EPOCH, 0L),
            )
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
        const val KEY_HIT = "hit"
        const val KEY_DEFINITIVE = "definitive"
        const val KEY_KEYS = "keys"
        const val KEY_VALUES = "values"

        const val KEY_GUARD_BLOCKED = "guard_blocked"
        const val KEY_GUARD_FAILURES = "guard_failures"
        const val KEY_GUARD_MODULE_VERSION = "guard_module_version"
        const val KEY_GUARD_FINGERPRINT = "guard_fingerprint"
        const val KEY_GUARD_RESET_EPOCH = "guard_reset_epoch"

        const val PREF_GUARD_HAS_REPORT = "has_report"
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
        internal fun warmupAll(context: Context) {
            val prefs = cachePrefs(context)
            val byJar = InstallDexResolvers.ALL_FEATURES.groupBy { InstallDexResolvers.jarPathFor(it) }
            for ((jarPath, features) in byJar) {
                val jar = File(jarPath).takeIf { it.isFile && it.canRead() } ?: continue
                warmupWithStore(
                    features = features,
                    jar = jar,
                    prefs = prefs,
                    remotePrefsProvider = { remoteCache },
                    batchScanner = { missing -> scanBatchWithNative(jar, missing) },
                )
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
                        mirrorToRemote(remotePrefsProvider(), key, raw)
                        return@synchronized if (entry.ready && entry.bindings.isNotEmpty()) {
                            ScanOutcome.Ready(entry.bindings)
                        } else {
                            ScanOutcome.Missing
                        }
                    }
                }

                val outcome = scanner(feature)
                persistOutcomeLocked(
                    outcome = outcome,
                    feature = feature,
                    key = key,
                    prefs = prefs,
                    remotePrefs = remotePrefsProvider(),
                    logPrefix = "DEXKIT_RESOLVED",
                    logInfo = logInfo,
                    logWarn = logWarn,
                )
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
        ) {
            synchronized(scanLock) {
                val remote = remotePrefsProvider()
                val missing =
                    features.filter { feature ->
                        val key = DexFeatureCache.buildKey(feature, jar)
                        val cached = prefs.getString(key, null)
                        if (cached != null && DexFeatureCache.decode(cached) != null) {
                            mirrorToRemote(remote, key, cached)
                            false
                        } else {
                            true
                        }
                    }
                if (missing.isEmpty()) return

                val outcomes = batchScanner(missing)
                val latestRemote = remotePrefsProvider()
                for (feature in missing) {
                    val key = DexFeatureCache.buildKey(feature, jar)
                    val outcome =
                        outcomes[feature]
                            ?: ScanOutcome.Failed(IllegalStateException("Missing scan outcome"))
                    persistOutcomeLocked(
                        outcome = outcome,
                        feature = feature,
                        key = key,
                        prefs = prefs,
                        remotePrefs = latestRemote,
                        logPrefix = "DEXKIT_WARMUP",
                        logInfo = logInfo,
                        logWarn = logWarn,
                    )
                }
            }
        }

        private fun persistOutcomeLocked(
            outcome: ScanOutcome,
            feature: String,
            key: String,
            prefs: SharedPreferences,
            remotePrefs: SharedPreferences?,
            logPrefix: String,
            logInfo: (String) -> Unit,
            logWarn: (String) -> Unit,
        ) {
            when (outcome) {
                is ScanOutcome.Ready -> {
                    val encoded = DexFeatureCache.encode(ready = true, bindings = outcome.bindings)
                    saveEntry(prefs, key, encoded)
                    mirrorToRemote(remotePrefs, key, encoded)
                    logInfo("$logPrefix feature=$feature bindings=${outcome.bindings.size}")
                }
                ScanOutcome.Missing -> {
                    val encoded = DexFeatureCache.encode(ready = false, bindings = emptyMap())
                    saveEntry(prefs, key, encoded)
                    mirrorToRemote(remotePrefs, key, encoded)
                    logInfo("$logPrefix feature=$feature bindings=0 state=missing")
                }
                is ScanOutcome.Failed -> {
                    // 一時例外やロード失敗では STATE_MISSING を永続化せず次回再試行させる
                    logWarn(
                        "${logPrefix}_FAILED feature=$feature ${outcome.error.javaClass.simpleName}: ${outcome.error.message}",
                    )
                }
            }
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

        internal fun saveEntry(prefs: SharedPreferences, key: String, encoded: String): Boolean {
            val edit = prefs.edit()
            val prefix = key.substringBefore('|') + "|"
            for (existing in prefs.all.keys) {
                if (existing != key && existing.startsWith(prefix)) edit.remove(existing)
            }
            return edit.putString(key, encoded).commit()
        }

        private fun mirrorToRemote(remote: SharedPreferences?, key: String, encoded: String) {
            if (remote == null) return
            runCatching { saveEntry(remote, key, encoded) }
        }
    }
}
