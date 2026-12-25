package net.ryuya_dev.installoptimization

import android.app.Application
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.DynamicColorsOptions
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal data class ModeState(
    val framework: String? = null,
    val selection: InstallMode = InstallMode.STOCK,
    val cpu: CpuSelection = CpuSelection(),
    val registrationBoost: Boolean = false,
    val skipThermalStandby: Boolean = false,
    val coalesceSettingsWrites: Boolean = false,
    val saving: Boolean = false,
    val error: Boolean = false,
    val cpuIssue: CpuIssue? = null,
    val crashGuardStatus: SystemServerCrashGuard.ReportedStatus =
        SystemServerCrashGuard.ReportedStatus.UNKNOWN,
    val crashGuardResetEpoch: Long = 0L,
    val crashGuardResetting: Boolean = false,
    val crashGuardResetError: Boolean = false,
)

/**
 * UI 設定読み込みワーカーと DexKit 事前スキャンワーカーを独立して駆動するためのディスパッチャ。
 * 初回起動時の DexKit スキャン中に UI の設定読み込み・接続表示がブロックされないことを保証する。
 */
internal class StartupTaskDispatcher(
    private val settingsExecutor: Executor,
    private val warmupExecutor: Executor,
) {
    fun dispatchOnServiceBind(loadSettingsTask: () -> Unit, warmupTask: () -> Unit) {
        settingsExecutor.execute(loadSettingsTask)
        warmupExecutor.execute(warmupTask)
    }
}

class InstallOptimizationApplication : Application() {
    private val mutableMode = MutableLiveData(ModeState())
    internal val mode: LiveData<ModeState> = mutableMode
    private val cpuProfiles by lazy { CpuProfiles(this) }
    internal val dexopt by lazy { DexoptController(this, cpuProfiles) }
    private val main = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(1, 1, 20, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread(task, "DexPilotUiWorker").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }
    /** DexKit の事前ウォームアップ専用ワーカー。UI 設定読み込み用 worker と完全に分離する。 */
    private val warmupWorker = ThreadPoolExecutor(1, 1, 20, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread(task, "DexPilotWarmupWorker").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }
    private val startupDispatcher = StartupTaskDispatcher(worker, warmupWorker)
    private var generation = 0L
    private var service: XposedService? = null
    private var preferences: SharedPreferences? = null

    override fun onCreate() {
        super.onCreate()
        val options = DynamicColorsOptions.Builder()
            .setPrecondition { _, _ -> isMaterialYouEnabled(this) }
            .build()
        DynamicColors.applyToActivitiesIfAvailable(this, options)
        XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
            override fun onServiceBind(bound: XposedService) {
                main.post {
                    generation = DexKitProvider.nextConnection()
                    val connectedGeneration = generation
                    service = bound
                    preferences = null
                    mutableMode.value = ModeState(selection = mutableMode.value?.selection ?: InstallMode.STOCK)
                    startupDispatcher.dispatchOnServiceBind(
                        loadSettingsTask = {
                            val loaded = runCatching {
                                val settings = bound.getRemotePreferences(InstallMode.GROUP)
                                val enabled = bound.scope.any { it == "system" || it == "android" }
                                val cpu = runCatching {
                                    cpuProfiles.reconnect(enabled) { route -> CpuRouting.publish(settings, route) }
                                }
                                val resetEpoch = runCatching {
                                    settings.getLong(SystemServerCrashGuard.KEY_RESET_EPOCH, 0L)
                                }.getOrDefault(0L)
                                val guardStatus = runCatching {
                                    SystemServerCrashGuard.readReportedStatus(
                                        this@InstallOptimizationApplication,
                                        resetEpoch,
                                    )
                                }.getOrDefault(SystemServerCrashGuard.ReportedStatus.UNKNOWN)
                                settings to ModeState(
                                    framework = bound.frameworkName,
                                    selection = InstallMode.read(settings),
                                    registrationBoost = settings.getBoolean(RegistrationBoost.KEY, false),
                                    skipThermalStandby = settings.getBoolean(ThermalInstallStandby.KEY, false),
                                    coalesceSettingsWrites = settings.getBoolean(InstallSettingsWrite.KEY, false),
                                    cpu = cpu.getOrElse { CpuSelection() },
                                    cpuIssue = cpu.exceptionOrNull()?.cpuIssue(),
                                    crashGuardStatus = guardStatus,
                                    crashGuardResetEpoch = resetEpoch,
                                )
                            }
                            main.post {
                                if (generation != connectedGeneration || service !== bound) return@post
                                loaded.onSuccess { (settings, state) ->
                                    preferences = settings
                                    mutableMode.value = state
                                }.onFailure {
                                    mutableMode.value = ModeState(error = true)
                                }
                            }
                        },
                        warmupTask = {
                            val cache = runCatching {
                                bound.getRemotePreferences(DexFeatureCache.REMOTE_GROUP)
                            }.getOrNull()
                            if (DexKitProvider.attachRemote(connectedGeneration, cache)) {
                                DexKitProvider.warmupAll(this@InstallOptimizationApplication, connectedGeneration)
                            }
                        },
                    )
                }
            }

            override fun onServiceDied(dead: XposedService) {
                main.post {
                    if (service !== dead) return@post
                    generation = DexKitProvider.nextConnection()
                    service = null
                    preferences = null
                    mutableMode.value = ModeState(selection = mutableMode.value?.selection ?: InstallMode.STOCK)
                }
            }
        })
    }

    /** 画面復帰時と Provider が保護状態を保存した時に最新の報告を読み直す。 */
    internal fun refreshCrashGuard() {
        main.post {
            val connectedGeneration = generation
            val epoch = mutableMode.value?.crashGuardResetEpoch ?: return@post
            worker.execute {
                val status = runCatching { SystemServerCrashGuard.readReportedStatus(this, epoch) }
                    .getOrDefault(SystemServerCrashGuard.ReportedStatus.UNKNOWN)
                main.post publish@{
                    val current = mutableMode.value ?: return@publish
                    if (generation == connectedGeneration && current.crashGuardResetEpoch == epoch &&
                        current.crashGuardStatus != status
                    ) mutableMode.value = current.copy(crashGuardStatus = status)
                }
            }
        }
    }

    /** RemotePreferences の resetEpoch を同期 commit() で更新し、CrashGuard を手動リセットする。 */
    internal fun resetCrashGuard() {
        val settings = preferences ?: return
        val connectedGeneration = generation
        val previous = mutableMode.value ?: return
        if (previous.saving || previous.crashGuardResetting) return
        mutableMode.value = previous.copy(crashGuardResetting = true, crashGuardResetError = false)
        worker.execute {
            val nextEpoch = runCatching {
                settings.getLong(SystemServerCrashGuard.KEY_RESET_EPOCH, previous.crashGuardResetEpoch) + 1L
            }.getOrDefault(previous.crashGuardResetEpoch + 1L)
            val committed = runCatching {
                settings.edit().putLong(SystemServerCrashGuard.KEY_RESET_EPOCH, nextEpoch).commit()
            }.getOrDefault(false)
            main.post {
                if (generation != connectedGeneration || preferences !== settings) return@post
                val current = mutableMode.value ?: return@post
                mutableMode.value = if (committed) {
                    current.copy(
                        crashGuardResetEpoch = nextEpoch,
                        crashGuardStatus = SystemServerCrashGuard.ReportedStatus.RESET_PENDING,
                        crashGuardResetting = false,
                        crashGuardResetError = false,
                    )
                } else {
                    current.copy(
                        crashGuardResetting = false,
                        crashGuardResetError = true,
                    )
                }
            }
        }
    }

    internal fun selectCpuCores(workload: CpuWorkload, cores: Int) {
        val settings = preferences ?: return
        val connectedGeneration = generation
        val bound = service ?: return
        val previous = mutableMode.value ?: return
        if (previous.saving || previous.crashGuardResetting || previous.cpu.count(workload) == cores || dexopt.state.value?.busy == true) return
        mutableMode.value = previous.copy(saving = true, error = false, cpuIssue = null)
        worker.execute {
            val applied = runCatching {
                if (bound.scope.none { it == "system" || it == "android" }) {
                    throw CpuSettingsException(CpuIssue.SCOPE_REQUIRED)
                }
                cpuProfiles.select(workload, cores) { route -> CpuRouting.publish(settings, route) }
            }
            main.post {
                if (generation != connectedGeneration || preferences !== settings) return@post
                val current = mutableMode.value ?: return@post
                mutableMode.value = current.copy(
                    saving = false,
                    cpu = applied.getOrElse { current.cpu },
                    error = false,
                    cpuIssue = applied.exceptionOrNull()?.cpuIssue(),
                )
            }
        }
    }

    private fun Throwable.cpuIssue(): CpuIssue {
        return (this as? CpuSettingsException)?.issue ?: run {
            Log.w(TAG, "Could not apply compilation CPU settings", this)
            CpuIssue.APPLY_FAILED
        }
    }

    internal fun selectRegistrationBoost(enabled: Boolean) =
        saveModePreference({ copy(registrationBoost = enabled) }) {
            putBoolean(RegistrationBoost.KEY, enabled)
        }

    internal fun selectSkipThermalStandby(enabled: Boolean) =
        saveModePreference({ copy(skipThermalStandby = enabled) }) {
            putBoolean(ThermalInstallStandby.KEY, enabled)
        }

    internal fun selectCoalesceSettingsWrites(enabled: Boolean) =
        saveModePreference({ copy(coalesceSettingsWrites = enabled) }) {
            putBoolean(InstallSettingsWrite.KEY, enabled)
        }

    internal fun selectMode(selection: InstallMode) =
        saveModePreference({ copy(selection = selection) }) {
            putString(InstallMode.SELECTION, selection.key)
        }

    private fun saveModePreference(
        update: ModeState.() -> ModeState,
        edit: SharedPreferences.Editor.() -> Unit,
    ) {
        val settings = preferences ?: return
        val connectedGeneration = generation
        val previous = mutableMode.value ?: return
        if (previous.saving || previous.crashGuardResetting) return
        val next = previous.update()
        if (next == previous) return
        mutableMode.value = previous.copy(saving = true, error = false, cpuIssue = null)
        worker.execute {
            val saved = runCatching {
                settings.edit().apply(edit).commit()
            }.getOrDefault(false)
            main.post {
                if (generation != connectedGeneration || preferences !== settings) return@post
                val current = mutableMode.value ?: return@post
                mutableMode.value = (if (saved) current.update() else current).copy(saving = false, error = !saved, cpuIssue = null)
            }
        }
    }
}
