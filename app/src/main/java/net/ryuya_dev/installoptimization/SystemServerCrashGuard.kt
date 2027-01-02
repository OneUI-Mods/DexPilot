package net.ryuya_dev.installoptimization

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.util.Log
import dev.ryuya.xposedkit.CancelHandle
import dev.ryuya.xposedkit.CrashGuardPolicy
import dev.ryuya.xposedkit.CrashGuardState
import dev.ryuya.xposedkit.CrashGuardStorage
import java.io.File
import java.util.concurrent.ScheduledThreadPoolExecutor

/**
 * system_server 向けブートループ防止 CrashGuard。
 *
 * 起動開始時に未完了の試行回数を記録する。最低 15 秒待ってから 5 秒ごとに起動完了を確認し、
 * 完了を検出した時点、または最大 50 秒の待機後に正常起動を確定する。
 * 600 秒窓で 3 回連続未完了起動が発生した場合は全 7 系統のフック登録を自動抑止し、
 * モジュール版更新・Build.FINGERPRINT 更新・RemotePreferences の resetEpoch 更新で解除する。
 */
internal class SystemServerCrashGuard(
    private val work: GenerationWork = GenerationWork(),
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
    private val healthyMinDelayMs: Long = CrashGuardPolicy.DEFAULT_SYSTEM_BOOT_HEALTHY_MIN_DELAY_MS,
    private val bootPollIntervalMs: Long = CrashGuardPolicy.DEFAULT_SYSTEM_BOOT_POLL_INTERVAL_MS,
    private val isBootCompleted: () -> Boolean = CrashGuardPolicy::isSystemBootCompleted,
) {
    /** アプリへの報告と起動判定に使う保護状態のスナップショット。 */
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
    private var scheduler: ScheduledThreadPoolExecutor? = null
    private var isShutdown = false
    private var scheduledHealthy: CancelHandle? = null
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
                val hadExisting = stateFile.isFile
                val existing = loadLocked()
                val fingerprint = fingerprintProvider()
                val effectiveEpoch = resetEpoch ?: existing.resetEpoch
                val epochChanged = resetEpoch != null && existing.resetEpoch != resetEpoch
                val resetTriggered = hadExisting &&
                    (existing.moduleVersion != moduleVersion || existing.scopeSignature != fingerprint || epochChanged)
                val current = when {
                    // キットの自動リセット対象に含まれない、世代を 0 に戻す変更にも対応する。
                    epochChanged -> CrashGuardPolicy.evaluateHealthy(moduleVersion, fingerprint, effectiveEpoch)
                    // 同じ起動中の再登録では、今回の加算分を先に差し引く。
                    isHotReload && !resetTriggered && !existing.disabled && existing.strikes > 0 ->
                        existing.copy(strikes = existing.strikes - 1)
                    else -> existing
                }
                val (evalAllowed, nextKit) = CrashGuardPolicy.evaluateBegin(
                    current = current,
                    moduleVersion = moduleVersion,
                    scopeSignature = fingerprint,
                    resetEpoch = effectiveEpoch,
                    nowMs = clockMs(),
                    // キットの試行回数には、まだ失敗していない今回の起動も含まれる。
                    maxStrikes = maxFailures + 1,
                    strikeWindowMs = windowMs,
                )
                val allowed = evalAllowed && !nextKit.disabled
                val state = nextKit.toGuardState()
                // 保存に失敗しても、許可済みのフック登録は続行する。
                if (nextKit != existing) saveLocked(nextKit)

                when {
                    resetTriggered -> logInfo("CRASH_GUARD_RESET version=$moduleVersion epoch=$effectiveEpoch")
                    !evalAllowed -> logWarn("CRASH_GUARD_BLOCKED failures=${state.failures} version=$moduleVersion", null)
                    !allowed -> logWarn(
                        "CRASH_GUARD_TRIPPED failures=${state.failures}/$maxFailures windowMs=$windowMs",
                        null,
                    )
                    !isHotReload && state.failures > 0 -> logWarn(
                        "CRASH_GUARD_INCOMPLETE_PREVIOUS failures=${state.failures}/$maxFailures",
                        null,
                    )
                }

                lastState = state
                AttemptResult(allowed = allowed, state = state, resetTriggered = resetTriggered)
            }
        notifyReported(result.state)
        return result
    }

    private fun createScheduler(): ScheduledThreadPoolExecutor =
        ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "DexPilotCrashGuard").apply { isDaemon = true }
        }.apply {
            setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
            removeOnCancelPolicy = true
        }

    /** 最低 15 秒待ってから起動完了を確認し、最大 50 秒で正常起動を確定するタスクを予約する。 */
    fun scheduleHealthy() {
        synchronized(lock) {
            if (isShutdown) return
            cancelScheduledHealthyLocked()
            val executor = scheduler ?: createScheduler().also { scheduler = it }
            val expectedGeneration = generation
            scheduledHealthy = CrashGuardPolicy.scheduleSystemHealthy(
                executor = executor,
                onHealthy = Runnable { work.run { markHealthyInternal(expectedGeneration) } },
                minDelayMs = healthyMinDelayMs,
                maxDelayMs = healthyDelayMs,
                pollIntervalMs = bootPollIntervalMs,
                isBootCompleted = isBootCompleted,
            )
        }
    }

    /** スケジューラを停止せず、現在の予約だけを解除する。 */
    fun cancelScheduledHealthy() {
        synchronized(lock) { cancelScheduledHealthyLocked() }
    }

    /** 現在の起動を正常完了として確定する。 */
    fun markHealthy() {
        markHealthyInternal(expectedGeneration = null)
    }

    /** ホットリロード受理時およびテスト終了時に予約を破棄し、スケジューラを解放する。 */
    fun shutdown() {
        val executor = synchronized(lock) {
            isShutdown = true
            cancelScheduledHealthyLocked()
            scheduler.also { scheduler = null }
        }
        executor?.shutdownNow()
    }

    internal fun currentSchedulerForTest(): ScheduledThreadPoolExecutor? = synchronized(lock) { scheduler }

    private fun markHealthyInternal(expectedGeneration: Long?) {
        val updated =
            synchronized(lock) {
                if (isShutdown || (expectedGeneration != null && expectedGeneration != generation)) return
                scheduledHealthy = null
                scheduler?.shutdown()
                scheduler = null
                val effectiveEpoch =
                    if (stateFile.isFile) loadLocked().resetEpoch else lastState?.resetEpoch ?: 0L
                val nextKit = CrashGuardPolicy.evaluateHealthy(moduleVersion, fingerprintProvider(), effectiveEpoch)
                saveLocked(nextKit)
                val healthy = nextKit.toGuardState()
                lastState = healthy
                logInfo("CRASH_GUARD_HEALTHY version=$moduleVersion")
                healthy
            }
        notifyReported(updated)
    }

    private fun cancelScheduledHealthyLocked() {
        generation += 1L
        scheduledHealthy?.cancel()
        scheduledHealthy = null
    }

    private fun notifyReported(state: GuardState) {
        val callback = onStateReported ?: return
        runCatching { callback(state) }.onFailure { error ->
            logWarn("CRASH_GUARD_REPORT_FAILED", error)
        }
    }

    private fun CrashGuardState.toGuardState(): GuardState {
        val pending = !disabled && strikes > 0
        val failures = if (disabled) maxFailures else (strikes - 1).coerceAtLeast(0)
        return GuardState(
            moduleVersion = moduleVersion,
            fingerprint = scopeSignature,
            resetEpoch = resetEpoch,
            pending = pending,
            pendingAtMs = if (pending) lastAttemptAtMs else 0L,
            failures = failures,
            windowStartMs = if (failures > 0) windowStartAtMs else 0L,
            blocked = disabled,
        )
    }

    private fun loadLocked(): CrashGuardState =
        CrashGuardStorage.read(stateFile, signatureKey = PROP_FINGERPRINT, onWarn = logWarn)

    private fun saveLocked(nextKit: CrashGuardState) =
        CrashGuardStorage.write(
            stateFile,
            nextKit,
            signatureKey = PROP_FINGERPRINT,
            comment = "DexPilot のシステム起動保護",
            onWarn = logWarn,
        )

    companion object {
        const val STATE_FILE = "/data/system/dexpilot_crash_guard.properties"
        const val KEY_RESET_EPOCH = "crash_guard_reset_epoch"
        const val WINDOW_MS = CrashGuardPolicy.DEFAULT_STRIKE_WINDOW_MS
        const val MAX_FAILURES = CrashGuardPolicy.DEFAULT_MAX_STRIKES
        const val HEALTHY_DELAY_MS = CrashGuardPolicy.DEFAULT_SYSTEM_HEALTHY_DELAY_MS

        // 旧形式のキー定数は互換性のために残し、キットには署名キーだけを指定する。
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
                putBoolean(DexKitProvider.KEY_GUARD_PENDING, state.pending)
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
        ): ReportedStatus = readReportedStatus(
            DexKitProvider.guardStatusPrefs(context), currentResetEpoch, moduleVersion, fingerprint,
        )

        internal fun readReportedStatus(
            prefs: SharedPreferences,
            currentResetEpoch: Long,
            moduleVersion: Int,
            fingerprint: String,
        ): ReportedStatus {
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
            return when {
                reportedEpoch != currentResetEpoch -> ReportedStatus.UNKNOWN
                blocked -> ReportedStatus.Blocked(failures)
                prefs.getBoolean(DexKitProvider.PREF_GUARD_PENDING, true) -> ReportedStatus.UNKNOWN
                else -> ReportedStatus.Healthy
            }
        }
    }
}
