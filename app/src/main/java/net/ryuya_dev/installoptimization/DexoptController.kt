package net.ryuya_dev.installoptimization

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import org.xmlpull.v1.XmlPullParser
import java.text.Collator
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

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

internal enum class DexIssue { ROOT_REQUIRED, READ_FAILED, START_FAILED, TIMED_OUT }
internal data class CompileProgress(val total: Int, val done: Int, val label: String)
internal data class CompileSummary(
    val compiled: Int,
    val unchanged: Int,
    val failed: Int,
    val cancelled: Boolean,
    val verified: Int = 0,
)
internal data class DexScreen(
    val apps: List<InstalledApp> = emptyList(),
    val rootReady: Boolean = false,
    val loaded: Boolean = false,
    val busy: Boolean = false,
    val issue: DexIssue? = null,
    val progress: CompileProgress? = null,
    val summary: CompileSummary? = null,
    val remaining: List<String> = emptyList(),
)

internal class DexoptController(private val context: Context, private val cpuProfiles: CpuProfiles) {
    private val mutableState = MutableLiveData(DexScreen())
    val state: LiveData<DexScreen> = mutableState
    private val main = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(1, 1, 20, TimeUnit.SECONDS, LinkedBlockingQueue())
        .apply { allowCoreThreadTimeOut(true) }
    private val resumePrefs by lazy {
        context.createDeviceProtectedStorageContext().getSharedPreferences("manual_compile", Context.MODE_PRIVATE)
    }
    var pendingRun: CompileRun? = null
        private set

    fun ensureLoaded() {
        if (mutableState.value?.loaded != true) refresh()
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

    fun resumeCompilation() {
        val current = mutableState.value ?: return
        val available = current.apps.associateBy { it.packageName }
        val targets = current.remaining.mapNotNull { available[it]?.takeIf(InstalledApp::canCompile) }
        if (targets.isNotEmpty()) compile(targets, batch = resumePrefs.getBoolean("batch", true))
    }

    fun stopAfterCurrent() {
        pendingRun?.stopAfterCurrent = true
    }

    private fun compile(targets: List<InstalledApp>, batch: Boolean) {
        val current = mutableState.value ?: return
        if (!current.rootReady || current.busy || pendingRun != null) return
        val request = CompileRun(targets, batch)
        pendingRun = request
        mutableState.value = current.copy(busy = true, issue = null, summary = null)
        if (!CompileNotificationService.begin(context)) {
            CompileNotificationService.stopServiceFallback(context)
            startFailed(request)
        }
    }

    fun startFailed(request: CompileRun) {
        if (pendingRun !== request) return
        pendingRun = null
        mutableState.value = mutableState.value?.copy(busy = false, issue = DexIssue.START_FAILED)
        CompileNotificationService.reportStartFailure(context)
    }

    fun timedOut(request: CompileRun, remaining: List<String>) {
        if (pendingRun !== request) return
        val current = mutableState.value ?: return
        val pending = (remaining + (current.remaining - request.targets.map { it.packageName }.toSet())).distinct()
        saveRemaining(pending, request.batch || pending.size > 1)
        mutableState.value = current.copy(progress = null, issue = DexIssue.TIMED_OUT, remaining = pending)
    }

    private fun saveRemaining(packages: List<String>, batch: Boolean) {
        runCatching {
            resumePrefs.edit().putString("remaining", packages.joinToString("\n")).putBoolean("batch", batch).apply()
        }.onFailure { Log.w(TAG, "未処理の一覧を保存できません", it) }
    }

    fun started(request: CompileRun, service: CompileNotificationService) {
        check(pendingRun === request)
        worker.execute {
            val summary = request.execute(
                priority = { cpuProfiles.commandPriority(request.batch) },
                compile = RootShell::compile,
                update = { progress ->
                    main.post {
                        if (pendingRun === request && !request.timedOut) {
                            runCatching { service.update(request, progress) }
                                .onFailure { Log.w(TAG, "進捗通知を更新できません", it) }
                            mutableState.value = mutableState.value?.copy(progress = progress)
                        }
                    }
                },
                finish = { result ->
                    check(main.post {
                        runCatching { service.finish(request, result) }
                            .onFailure { CompileNotificationService.stopServiceFallback(context) }
                    })
                },
                stopService = { CompileNotificationService.stopServiceFallback(context) },
            )
            main.post {
                if (pendingRun !== request) return@post
                pendingRun = null
                val current = checkNotNull(mutableState.value)
                if (request.timedOut) {
                    mutableState.value = current.copy(busy = false, progress = null)
                } else {
                    if (current.remaining.isNotEmpty()) {
                        val count = summary.compiled + summary.verified + summary.unchanged + summary.failed
                        val processed = request.targets.take(count).mapTo(hashSetOf()) { it.packageName }
                        saveRemaining(current.remaining - processed, resumePrefs.getBoolean("batch", true))
                    }
                    // 一覧の再取得まで操作を無効にして、完了直後の二重投入を防ぐ。
                    mutableState.value = current.copy(progress = null)
                    loadAsync(current.copy(progress = null, summary = summary))
                }
            }
        }
    }

    fun refresh() {
        val previous = mutableState.value ?: DexScreen()
        if (previous.busy) return
        mutableState.value = previous.copy(busy = true, issue = null, summary = null, progress = null)
        loadAsync(previous)
    }

    private fun loadAsync(previous: DexScreen) {
        worker.execute {
            val next = runCatching { load().copy(summary = previous.summary) }.getOrElse {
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
            runCatching { RootShell.artStatus() }.getOrNull()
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
        val ready = root && parsed != null
        val pending = resumePrefs.getString("remaining", null).orEmpty().lineSequence().filter { it.isNotBlank() }.toList()
        val remaining = if (ready && pending.isNotEmpty()) {
            val available = apps.asSequence().filter { it.canCompile }.map { it.packageName }.toHashSet()
            pending.filter { it in available }
        } else pending
        return DexScreen(apps = apps, rootReady = ready, loaded = true, issue = issue, remaining = remaining)
    }
}
