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
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * system_server 向けブートループ防止 CrashGuard。
 *
 * 起動開始時に未完了フラグを一時ファイル＋fd.sync()＋原子リネームで永続化し、
 * 50 秒後のバックグラウンド遅延タスクで正常起動として確定する。
 * 600 秒窓で 3 回連続未完了起動が発生した場合は全 7 系統のフック登録を自動抑止し、
 * モジュール版更新・Build.FINGERPRINT 更新・RemotePreferences の resetEpoch 更新で解除する。
 */
internal class SystemServerCrashGuard(
    private val stateFile: File = File(STATE_FILE),
    private val moduleVersion: Int = BuildConfig.VERSION_CODE,
    private val fingerprintProvider: () -> String = { currentFingerprint() },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val healthyDelayMs: Long = HEALTHY_DELAY_MS,
    private val windowMs: Long = WINDOW_MS,
    private val maxFailures: Int = MAX_FAILURES,
    private val logWarn: (String, Throwable?) -> Unit = { message, error ->
        if (error != null) Log.w(TAG, message, error) else Log.w(TAG, message)
    },
    private val logInfo: (String) -> Unit = { message -> Log.i(TAG, message) },
    private val onStateReported: ((GuardState) -> Unit)? = null,
) {
    /** 永続化される保護状態のスナップショット。 */
    internal data class GuardState(
        val moduleVersion: Int = 0,
        val fingerprint: String = "",
        val resetEpoch: Long = 0L,
        val pending: Boolean = false,
        val pendingAtMs: Long = 0L,
        val failures: Int = 0,
        val windowStartMs: Long = 0L,
        val blocked: Boolean = false,
    )

    /** 起動試行時の判定結果。 */
    internal data class AttemptResult(
        val allowed: Boolean,
        val state: GuardState,
        val resetTriggered: Boolean = false,
    )

    /** アプリ UI 向けの保護状態表現。 */
    internal sealed interface ReportedStatus {
        data object UNKNOWN : ReportedStatus

        data object Healthy : ReportedStatus

        data object RESET_PENDING : ReportedStatus

        data class Blocked(val failures: Int) : ReportedStatus
    }

    private val lock = Any()
    private val scheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "DexPilotCrashGuard").apply { isDaemon = true }
        }
    private var scheduledHealthy: ScheduledFuture<*>? = null
    private var generation: Long = 0L
    private var lastState: GuardState? = null

    /**
     * 起動試行を開始し、フック登録を許可するかどうかを判定する。
     *
     * @param resetEpoch RemotePreferences から読み取った手動リセット世代番号（未設定時は null）
     * @param isHotReload ホットリロード経由の再登録であれば true
     */
    fun beginAttempt(resetEpoch: Long?, isHotReload: Boolean = false): AttemptResult {
        val result =
            synchronized(lock) {
                cancelScheduledHealthyLocked()
                val existing = loadLocked()
                val now = clockMs()
                val fingerprint = fingerprintProvider()
                val versionChanged = existing != null && existing.moduleVersion != moduleVersion
                val fingerprintChanged = existing != null && existing.fingerprint != fingerprint
                val epochChanged =
                    existing != null && resetEpoch != null && existing.resetEpoch != resetEpoch
                val resetTriggered = versionChanged || fingerprintChanged || epochChanged
                val effectiveEpoch = resetEpoch ?: existing?.resetEpoch ?: 0L

                val nextResult =
                    when {
                        existing == null || resetTriggered -> {
                            val next =
                                GuardState(
                                    moduleVersion = moduleVersion,
                                    fingerprint = fingerprint,
                                    resetEpoch = effectiveEpoch,
                                    pending = true,
                                    pendingAtMs = now,
                                    failures = 0,
                                    windowStartMs = 0L,
                                    blocked = false,
                                )
                            saveLocked(next)
                            if (resetTriggered) {
                                logInfo("CRASH_GUARD_RESET version=$moduleVersion epoch=$effectiveEpoch")
                            }
                            AttemptResult(allowed = true, state = next, resetTriggered = resetTriggered)
                        }
                        existing.blocked -> {
                            logWarn("CRASH_GUARD_BLOCKED failures=${existing.failures} version=$moduleVersion", null)
                            AttemptResult(allowed = false, state = existing)
                        }
                        existing.pending && !isHotReload -> {
                            val elapsedFromPending =
                                if (now >= existing.pendingAtMs) now - existing.pendingAtMs else 0L
                            if (elapsedFromPending <= windowMs) {
                                val elapsedFromWindow =
                                    if (now >= existing.windowStartMs) now - existing.windowStartMs else 0L
                                val withinWindow =
                                    existing.failures > 0 &&
                                        existing.windowStartMs > 0L &&
                                        elapsedFromWindow <= windowMs
                                val newFailures = if (withinWindow) existing.failures + 1 else 1
                                val newWindowStart = if (withinWindow) existing.windowStartMs else now
                                if (newFailures >= maxFailures) {
                                    val blockedState =
                                        existing.copy(
                                            pending = false,
                                            pendingAtMs = 0L,
                                            failures = newFailures,
                                            windowStartMs = newWindowStart,
                                            blocked = true,
                                        )
                                    saveLocked(blockedState)
                                    logWarn(
                                        "CRASH_GUARD_TRIPPED failures=$newFailures/$maxFailures windowMs=$windowMs",
                                        null,
                                    )
                                    AttemptResult(allowed = false, state = blockedState)
                                } else {
                                    val incremented =
                                        existing.copy(
                                            pending = true,
                                            pendingAtMs = now,
                                            failures = newFailures,
                                            windowStartMs = newWindowStart,
                                            blocked = false,
                                        )
                                    saveLocked(incremented)
                                    logWarn(
                                        "CRASH_GUARD_INCOMPLETE_PREVIOUS failures=$newFailures/$maxFailures",
                                        null,
                                    )
                                    AttemptResult(allowed = true, state = incremented)
                                }
                            } else {
                                val fresh =
                                    existing.copy(
                                        pending = true,
                                        pendingAtMs = now,
                                        failures = 0,
                                        windowStartMs = 0L,
                                        blocked = false,
                                    )
                                saveLocked(fresh)
                                AttemptResult(allowed = true, state = fresh)
                            }
                        }
                        else -> {
                            val armed = existing.copy(pending = true, pendingAtMs = now)
                            saveLocked(armed)
                            AttemptResult(allowed = true, state = armed)
                        }
                    }

                lastState = nextResult.state
                nextResult
            }
        notifyReported(result.state)
        return result
    }

    /** 起動 50 秒後に markHealthy() を実行するバックグラウンド遅延タスクを予約する。 */
    fun scheduleHealthy() {
        synchronized(lock) {
            cancelScheduledHealthyLocked()
            val expectedGeneration = generation
            scheduledHealthy =
                scheduler.schedule(
                    { markHealthyInternal(expectedGeneration) },
                    healthyDelayMs,
                    TimeUnit.MILLISECONDS,
                )
        }
    }

    /** ホットリロード時に旧タイマーを解除する。 */
    fun cancelScheduledHealthy() {
        synchronized(lock) { cancelScheduledHealthyLocked() }
    }

    /** 現在の起動を正常完了として確定する。 */
    fun markHealthy() {
        markHealthyInternal(expectedGeneration = null)
    }

    /** スケジューラを停止する（テスト終了時の解放用）。 */
    fun shutdown() {
        synchronized(lock) { cancelScheduledHealthyLocked() }
        scheduler.shutdownNow()
    }

    private fun markHealthyInternal(expectedGeneration: Long?) {
        val updated =
            synchronized(lock) {
                if (expectedGeneration != null && expectedGeneration != generation) return
                scheduledHealthy = null
                val base =
                    loadLocked()
                        ?: lastState
                        ?: GuardState(moduleVersion = moduleVersion, fingerprint = fingerprintProvider())
                val healthy =
                    base.copy(
                        moduleVersion = moduleVersion,
                        fingerprint = fingerprintProvider(),
                        pending = false,
                        pendingAtMs = 0L,
                        failures = 0,
                        windowStartMs = 0L,
                        blocked = false,
                    )
                saveLocked(healthy)
                lastState = healthy
                logInfo("CRASH_GUARD_HEALTHY version=$moduleVersion")
                healthy
            }
        notifyReported(updated)
    }

    private fun cancelScheduledHealthyLocked() {
        generation += 1L
        scheduledHealthy?.cancel(false)
        scheduledHealthy = null
    }

    private fun notifyReported(state: GuardState) {
        val callback = onStateReported ?: return
        runCatching { callback(state) }.onFailure { error ->
            logWarn("CRASH_GUARD_REPORT_FAILED", error)
        }
    }

    private fun loadLocked(): GuardState? {
        if (!stateFile.exists()) return null
        return try {
            val props = Properties()
            FileInputStream(stateFile).use { props.load(it) }
            GuardState(
                moduleVersion = props.getProperty(PROP_MODULE_VERSION)?.toIntOrNull() ?: 0,
                fingerprint = props.getProperty(PROP_FINGERPRINT).orEmpty(),
                resetEpoch = props.getProperty(PROP_RESET_EPOCH)?.toLongOrNull() ?: 0L,
                pending = props.getProperty(PROP_PENDING)?.toBooleanStrictOrNull() ?: false,
                pendingAtMs = props.getProperty(PROP_PENDING_AT)?.toLongOrNull() ?: 0L,
                failures = props.getProperty(PROP_FAILURES)?.toIntOrNull() ?: 0,
                windowStartMs = props.getProperty(PROP_WINDOW_START)?.toLongOrNull() ?: 0L,
                blocked = props.getProperty(PROP_BLOCKED)?.toBooleanStrictOrNull() ?: false,
            )
        } catch (error: Throwable) {
            logWarn("CRASH_GUARD_LOAD_FAILED path=${stateFile.path}", error)
            null
        }
    }

    private fun saveLocked(state: GuardState) {
        val temp = File("${stateFile.path}.tmp")
        try {
            stateFile.parentFile?.let { parent -> if (!parent.exists()) parent.mkdirs() }
            val props =
                Properties().apply {
                    setProperty(PROP_MODULE_VERSION, state.moduleVersion.toString())
                    setProperty(PROP_FINGERPRINT, state.fingerprint)
                    setProperty(PROP_RESET_EPOCH, state.resetEpoch.toString())
                    setProperty(PROP_PENDING, state.pending.toString())
                    setProperty(PROP_PENDING_AT, state.pendingAtMs.toString())
                    setProperty(PROP_FAILURES, state.failures.toString())
                    setProperty(PROP_WINDOW_START, state.windowStartMs.toString())
                    setProperty(PROP_BLOCKED, state.blocked.toString())
                }
            FileOutputStream(temp).use { out ->
                props.store(out, "DexPilot SystemServer CrashGuard")
                out.flush()
                out.fd.sync()
            }
            if (!temp.renameTo(stateFile)) {
                temp.delete()
                logWarn("CRASH_GUARD_RENAME_FAILED path=${stateFile.path}", null)
            }
        } catch (error: Throwable) {
            runCatching { if (temp.exists()) temp.delete() }
            logWarn("CRASH_GUARD_SAVE_FAILED path=${stateFile.path}", error)
        }
    }

    companion object {
        const val STATE_FILE = "/data/system/dexpilot_crash_guard.properties"
        const val KEY_RESET_EPOCH = "crash_guard_reset_epoch"
        const val WINDOW_MS = 600_000L
        const val MAX_FAILURES = 3
        const val HEALTHY_DELAY_MS = 50_000L

        private const val PROP_MODULE_VERSION = "module_version"
        private const val PROP_FINGERPRINT = "fingerprint"
        private const val PROP_RESET_EPOCH = "reset_epoch"
        private const val PROP_PENDING = "pending"
        private const val PROP_PENDING_AT = "pending_at_ms"
        private const val PROP_FAILURES = "failures"
        private const val PROP_WINDOW_START = "window_start_ms"
        private const val PROP_BLOCKED = "blocked"

        internal fun currentFingerprint(): String =
            runCatching { Build.FINGERPRINT }.getOrNull().orEmpty()

        /** RemotePreferences から手動リセット世代番号を読み取る。 */
        fun readResetEpoch(settings: SharedPreferences?): Long? =
            runCatching {
                if (settings == null || !settings.contains(KEY_RESET_EPOCH)) {
                    null
                } else {
                    settings.getLong(KEY_RESET_EPOCH, 0L)
                }
            }.getOrNull()

        /** system_server からアプリ側 Provider へ報告するための Bundle を生成する。 */
        internal fun toReportBundle(state: GuardState): Bundle =
            Bundle().apply {
                putBoolean(DexKitProvider.KEY_GUARD_BLOCKED, state.blocked)
                putInt(DexKitProvider.KEY_GUARD_FAILURES, state.failures)
                putInt(DexKitProvider.KEY_GUARD_MODULE_VERSION, state.moduleVersion)
                putString(DexKitProvider.KEY_GUARD_FINGERPRINT, state.fingerprint)
                putLong(DexKitProvider.KEY_GUARD_RESET_EPOCH, state.resetEpoch)
            }

        /** アプリ UI 表示用に DE ストレージの報告状態を読み取る。 */
        internal fun readReportedStatus(
            context: Context,
            currentResetEpoch: Long,
            moduleVersion: Int = BuildConfig.VERSION_CODE,
            fingerprint: String = currentFingerprint(),
        ): ReportedStatus {
            val prefs = DexKitProvider.guardStatusPrefs(context)
            val hasReport = prefs.getBoolean(DexKitProvider.PREF_GUARD_HAS_REPORT, false)
            if (!hasReport) return ReportedStatus.UNKNOWN
            val reportedVersion = prefs.getInt(DexKitProvider.PREF_GUARD_MODULE_VERSION, -1)
            val reportedFingerprint =
                prefs.getString(DexKitProvider.PREF_GUARD_FINGERPRINT, null).orEmpty()
            val reportedEpoch = prefs.getLong(DexKitProvider.PREF_GUARD_RESET_EPOCH, 0L)
            if (reportedVersion != moduleVersion || reportedFingerprint != fingerprint) {
                return ReportedStatus.UNKNOWN
            }
            if (currentResetEpoch > reportedEpoch) {
                return ReportedStatus.RESET_PENDING
            }
            val blocked = prefs.getBoolean(DexKitProvider.PREF_GUARD_BLOCKED, false)
            val failures = prefs.getInt(DexKitProvider.PREF_GUARD_FAILURES, 0)
            return if (blocked) ReportedStatus.Blocked(failures) else ReportedStatus.Healthy
        }
    }
}
