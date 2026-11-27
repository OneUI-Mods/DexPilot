package dev.ryuya.installoptimization

import android.app.Application
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.google.android.material.color.DynamicColors
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal data class ModeState(
    val framework: String? = null,
    val selection: InstallMode = InstallMode.STOCK,
    val cpu: CpuSelection = CpuSelection(),
    val saving: Boolean = false,
    val error: Boolean = false,
)

class InstallOptimizationApplication : Application() {
    private val mutableMode = MutableLiveData(ModeState())
    internal val mode: LiveData<ModeState> = mutableMode
    private val cpuProfiles by lazy { CpuProfiles(this) }
    internal val dexopt by lazy { DexoptController(this, cpuProfiles) }
    private val main = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(1, 1, 20, TimeUnit.SECONDS, LinkedBlockingQueue())
        .apply { allowCoreThreadTimeOut(true) }
    private var service: XposedService? = null
    private var preferences: SharedPreferences? = null

    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
            override fun onServiceBind(bound: XposedService) {
                main.post {
                    service = bound
                    preferences = null
                    mutableMode.value = ModeState(selection = mutableMode.value?.selection ?: InstallMode.STOCK)
                    worker.execute {
                        val loaded = runCatching {
                            val settings = bound.getRemotePreferences(InstallMode.GROUP)
                            settings to ModeState(
                                framework = bound.frameworkName,
                                selection = InstallMode.read(settings),
                                cpu = runCatching { cpuProfiles.selection() }.getOrElse { CpuSelection() },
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
                    }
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

    internal fun selectCpuCores(workload: CpuWorkload, cores: Int) {
        val settings = preferences ?: return
        val previous = mutableMode.value ?: return
        if (previous.saving || previous.cpu.count(workload) == cores || dexopt.state.value?.busy == true) return
        mutableMode.value = previous.copy(saving = true, error = false)
        worker.execute {
            val applied = runCatching {
                cpuProfiles.select(workload, cores) { values -> CpuRouting.publish(settings, values) }
            }.getOrNull()
            main.post {
                if (preferences !== settings) return@post
                mutableMode.value = previous.copy(cpu = applied ?: previous.cpu, error = applied == null)
            }
        }
    }

    internal fun selectMode(selection: InstallMode) {
        val settings = preferences ?: return
        val previous = mutableMode.value ?: return
        if (previous.saving || previous.selection == selection) return
        mutableMode.value = previous.copy(saving = true, error = false)
        worker.execute {
            val saved = runCatching {
                settings.edit().putString(InstallMode.SELECTION, selection.key).commit()
            }.getOrDefault(false)
            main.post {
                if (preferences !== settings) return@post
                mutableMode.value = previous.copy(selection = if (saved) selection else previous.selection, error = !saved)
            }
        }
    }
}
