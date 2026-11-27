package dev.ryuya.installoptimization

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import java.text.Collator
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal data class InstalledApp(val packageName: String, val label: String, val status: DexStatus) {
    val canCompile get() = status != DexStatus.NO_DEX && status != DexStatus.FULL
}
internal enum class DexIssue { ROOT_REQUIRED, READ_FAILED }
internal data class CompileProgress(val total: Int, val done: Int, val label: String)
internal data class CompileSummary(val succeeded: Int, val failed: Int, val cancelled: Boolean)
internal data class DexScreen(
    val apps: List<InstalledApp> = emptyList(),
    val rootReady: Boolean = false,
    val loaded: Boolean = false,
    val busy: Boolean = false,
    val issue: DexIssue? = null,
    val progress: CompileProgress? = null,
    val summary: CompileSummary? = null,
)

internal class DexoptController(private val context: Context, private val cpuProfiles: CpuProfiles) {
    private val mutableState = MutableLiveData(DexScreen())
    val state: LiveData<DexScreen> = mutableState
    private val main = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(1, 1, 20, TimeUnit.SECONDS, LinkedBlockingQueue())
        .apply { allowCoreThreadTimeOut(true) }
    private val stopRequested = AtomicBoolean()

    fun ensureLoaded() {
        if (mutableState.value?.loaded != true) refresh()
    }

    fun refresh() = start { previous ->
        load().copy(summary = previous.summary)
    }

    fun compileApp(packageName: String) {
        val current = mutableState.value ?: return
        val app = current.apps.firstOrNull { it.packageName == packageName && it.canCompile } ?: return
        compile(listOf(app), batch = false)
    }

    fun compileAll() {
        val apps = mutableState.value?.apps?.filter { it.canCompile }.orEmpty()
        if (apps.isNotEmpty()) compile(apps, batch = true)
    }

    fun stopAfterCurrent() {
        stopRequested.set(true)
    }

    private fun compile(targets: List<InstalledApp>, batch: Boolean) {
        if (mutableState.value?.rootReady != true) return
        start { previous ->
            var succeeded = 0
            var failed = 0
            val priority = runCatching { cpuProfiles.commandPriority(batch) }.getOrNull()
            for (app in targets) {
                if (stopRequested.get()) break
                mutableState.postValue(previous.copy(busy = true, summary = null,
                    progress = CompileProgress(targets.size, succeeded + failed, app.label)))
                if (runCatching { RootShell.compile(app.packageName, priority) }.getOrDefault(false)) {
                    succeeded++
                } else {
                    failed++
                }
            }
            val summary = CompileSummary(succeeded, failed, succeeded + failed < targets.size)
            load().copy(summary = summary)
        }
    }

    private fun start(action: (DexScreen) -> DexScreen) {
        val previous = mutableState.value ?: DexScreen()
        if (previous.busy) return
        stopRequested.set(false)
        mutableState.value = previous.copy(busy = true, issue = null, summary = null, progress = null)
        worker.execute {
            val next = runCatching { action(previous) }.getOrElse {
                previous.copy(loaded = true, issue = DexIssue.READ_FAILED)
            }
            main.post { mutableState.value = next.copy(busy = false, progress = null) }
        }
    }

    private fun load(): DexScreen {
        val manager = context.packageManager
        val installed = manager.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
        val root = RootShell.available()
        val parsed = if (root) {
            runCatching {
                ArtStatusParser.parse(RootShell.run("pm art dump", 90).requireSuccess())
                    .also { check(it.isNotEmpty()) }
            }.getOrNull()
        } else null
        val collator = Collator.getInstance()
        val apps = installed.map { app ->
            val status = if ((app.flags and ApplicationInfo.FLAG_HAS_CODE) == 0) {
                DexStatus.NO_DEX
            } else {
                parsed?.get(app.packageName) ?: DexStatus.UNKNOWN
            }
            InstalledApp(app.packageName, app.loadLabel(manager).toString(), status)
        }.sortedWith { a, b ->
            collator.compare(a.label, b.label).takeIf { it != 0 } ?: a.packageName.compareTo(b.packageName)
        }
        val issue = when {
            !root -> DexIssue.ROOT_REQUIRED
            parsed == null -> DexIssue.READ_FAILED
            else -> null
        }
        return DexScreen(apps = apps, rootReady = root && parsed != null, loaded = true, issue = issue)
    }
}
