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
                                if (service !== bound) return@post
                                loaded.onSuccess { (settings, state) ->
                                    preferences = settings
                                    mutableMode.value = state
                                }.onFailure {
                                    mutableMode.value = ModeState(error = true)
                                }
                            }
                        },
                        warmupTask = {
                            DexKitProvider.remoteCache = runCatching {
                                bound.getRemotePreferences(DexFeatureCache.REMOTE_GROUP)
                            }.getOrNull()
                            DexKitProvider.warmupAll(this@InstallOptimizationApplication)
                        },
                    )
                }
            }

            override fun onServiceDied(dead: XposedService) {
                main.post {
                    if (service !== dead) return@post
                    service = null
                    preferences = null
                    mutableMode.value = ModeState(selection = mutableMode.value?.selection ?: InstallMode.STOCK)
                }
            }
        })
    }

    /** RemotePreferences の resetEpoch を同期 commit() で更新し、CrashGuard を手動リセットする。 */
    internal fun resetCrashGuard() {
        val settings = preferences ?: return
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
                if (preferences !== settings) return@post
                mutableMode.value = if (committed) {
                    previous.copy(
                        crashGuardResetEpoch = nextEpoch,
                        crashGuardStatus = SystemServerCrashGuard.ReportedStatus.RESET_PENDING,
                        crashGuardResetting = false,
                        crashGuardResetError = false,
                    )
                } else {
                    previous.copy(
                        crashGuardResetting = false,
                        crashGuardResetError = true,
                    )
                }
            }
        }
    }

    internal fun selectCpuCores(workload: CpuWorkload, cores: Int) {
        val settings = preferences ?: return
        val bound = service ?: return
        val previous = mutableMode.value ?: return
        if (previous.saving || previous.cpu.count(workload) == cores || dexopt.state.value?.busy == true) return
        mutableMode.value = previous.copy(saving = true, error = false, cpuIssue = null)
        worker.execute {
            val applied = runCatching {
                if (bound.scope.none { it == "system" || it == "android" }) {
                    throw CpuSettingsException(CpuIssue.SCOPE_REQUIRED)
                }
                cpuProfiles.select(workload, cores) { route -> CpuRouting.publish(settings, route) }
            }
            main.post {
                if (preferences !== settings) return@post
                mutableMode.value = previous.copy(
                    cpu = applied.getOrElse { previous.cpu },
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
        val previous = mutableMode.value ?: return
        if (previous.saving) return
        val next = previous.update()
        if (next == previous) return
        mutableMode.value = previous.copy(saving = true, error = false, cpuIssue = null)
        worker.execute {
            val saved = runCatching {
                settings.edit().apply(edit).commit()
            }.getOrDefault(false)
            main.post {
                if (preferences !== settings) return@post
                mutableMode.value = (if (saved) next else previous).copy(error = !saved, cpuIssue = null)
            }
        }
    }
}
