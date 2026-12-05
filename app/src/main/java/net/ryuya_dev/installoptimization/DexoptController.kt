package net.ryuya_dev.installoptimization

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import org.xmlpull.v1.XmlPullParser
import java.text.Collator
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal enum class DexRestriction { DEBUGGABLE, VM_SAFE_MODE, EMBEDDED_DEX }

internal data class InstalledApp(
    val packageName: String,
    val label: String,
    val status: DexStatus,
    val restriction: DexRestriction? = null,
) {
    val canCompile get() = restriction == null && status != DexStatus.NO_DEX && status != DexStatus.FULL
    val canCompilePartialOrUncompiled get() =
        canCompile && (status == DexStatus.PARTIAL || status == DexStatus.UNCOMPILED)

    fun matches(terms: List<String>, filter: DexStatus?): Boolean =
        (filter == null || status == filter) && terms.all {
            label.contains(it, ignoreCase = true) || packageName.contains(it, ignoreCase = true)
        }
}

private val searchSeparator = Regex("[\\s\\p{Z}]+")

internal fun appSearchTerms(query: CharSequence?): List<String> =
    query?.trim()?.takeIf { it.isNotEmpty() }?.split(searchSeparator).orEmpty()

internal enum class DexIssue { ROOT_REQUIRED, READ_FAILED }
internal data class CompileProgress(val total: Int, val done: Int, val label: String)
internal data class CompileSummary(
    val compiled: Int,
    val unchanged: Int,
    val failed: Int,
    val cancelled: Boolean,
)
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

    fun compileAll() = compileBatch { it.canCompile }

    fun compilePartialAndUncompiled() = compileBatch { it.canCompilePartialOrUncompiled }

    private fun compileBatch(matches: (InstalledApp) -> Boolean) {
        val apps = mutableState.value?.apps?.filter(matches).orEmpty()
        if (apps.isNotEmpty()) compile(apps, batch = true)
    }

    fun stopAfterCurrent() {
        stopRequested.set(true)
    }

    private fun compile(targets: List<InstalledApp>, batch: Boolean) {
        if (mutableState.value?.rootReady != true || mutableState.value?.busy == true) return
        CompileNotificationService.begin(context, targets.size, targets.first().label, batch)
        start { previous ->
            var compiled = 0
            var unchanged = 0
            var failed = 0
            val priority = runCatching { cpuProfiles.commandPriority(batch) }.getOrNull()
            for (app in targets) {
                if (stopRequested.get()) break
                CompileNotificationService.update(context, targets.size,
                    compiled + unchanged + failed, app.label)
                mutableState.postValue(previous.copy(busy = true, summary = null,
                    progress = CompileProgress(targets.size, compiled + unchanged + failed, app.label)))
                when (runCatching { RootShell.compile(app.packageName, priority) }.getOrDefault(CompileResult.FAILED)) {
                    CompileResult.COMPILED -> compiled++
                    CompileResult.UNCHANGED -> unchanged++
                    CompileResult.FAILED -> failed++
                }
            }
            val summary = CompileSummary(compiled, unchanged, failed, compiled + unchanged + failed < targets.size)
            CompileNotificationService.finish(context, summary)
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

    private fun usesEmbeddedDex(manager: PackageManager, app: ApplicationInfo): Boolean = runCatching {
        val baseApk = ApplicationInfo(app).apply {
            splitSourceDirs = null
            splitPublicSourceDirs = null
        }
        val resources = manager.getResourcesForApplication(baseApk)
        resources.assets.openXmlResourceParser("AndroidManifest.xml").use { parser ->
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != XmlPullParser.START_TAG) continue
                if (parser.depth == 1 && (parser.name != "manifest" ||
                        parser.getAttributeValue(null, "package") != app.packageName ||
                        parser.getAttributeValue(null, "split") != null)
                ) return@runCatching false
                if (parser.depth == 2 && parser.name == "application") {
                    val attributes = resources.obtainAttributes(parser, intArrayOf(android.R.attr.useEmbeddedDex))
                    try {
                        return@runCatching attributes.getBoolean(0, false)
                    } finally {
                        attributes.recycle()
                    }
                }
            }
        }
        false
    }.getOrDefault(false)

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
            val restriction = when {
                status == DexStatus.NO_DEX -> null
                app.flags and ApplicationInfo.FLAG_VM_SAFE_MODE != 0 -> DexRestriction.VM_SAFE_MODE
                app.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 -> DexRestriction.DEBUGGABLE
                (status == DexStatus.UNCOMPILED || status == DexStatus.PARTIAL) &&
                    usesEmbeddedDex(manager, app) -> DexRestriction.EMBEDDED_DEX
                else -> null
            }
            InstalledApp(app.packageName, app.loadLabel(manager).toString(), status, restriction)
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
