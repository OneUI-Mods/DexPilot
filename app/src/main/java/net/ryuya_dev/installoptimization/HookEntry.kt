package net.ryuya_dev.installoptimization

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.SharedPreferences
import android.os.Build
import android.os.CancellationSignal
import android.os.Process
import android.os.SystemClock
import android.util.Log
import dev.ryuya.xposedkit.InlineDeoptimizer
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.io.File
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class HookEntry : XposedModule() {
    private val crashGuard = SystemServerCrashGuard(
        onStateReported = { state -> DexFeatureCache.reportCrashGuardAsync(state) },
    )
    @Volatile private var hostLoader: ClassLoader? = null
    @Volatile private var preferences: SharedPreferences? = null
    @Volatile private var deferred: DeferredDexopt? = null

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        hostLoader = param.classLoader
        register(param.classLoader, isHotReload = false)
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        crashGuard.cancelScheduledHealthy()
        val loader = hostLoader ?: return false
        if (deferred?.allowReload() == false) return false
        param.setSavedInstanceState(loader)
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        if (!param.isSystemServer) return
        crashGuard.cancelScheduledHealthy()
        val loader = param.savedInstanceState as? ClassLoader ?: return
        hostLoader = loader
        val outcome = register(loader, isHotReload = true)
        if (outcome != RegisterOutcome.FAILED) {
            param.oldHookHandles.forEach { runCatching { it.unhook() } }
            if (outcome == RegisterOutcome.REGISTERED) {
                Log.i(TAG, "ONEUI_MODS_HOT_RELOAD package=${BuildConfig.APPLICATION_ID} version=${BuildConfig.VERSION_CODE} pid=${Process.myPid()}")
            }
        }
    }

    private enum class RegisterOutcome { REGISTERED, SUPPRESSED, FAILED }

    private fun settings(): SharedPreferences? = runCatching {
        preferences ?: getRemotePreferences(InstallMode.GROUP).also { preferences = it }
    }.getOrNull()

    private fun register(loader: ClassLoader, isHotReload: Boolean): RegisterOutcome {
        // メーカー名によるハードコード縛りは行わず、SDK と services.jar / service-art.jar の契約一致で判定する
        if (Build.VERSION.SDK_INT < 37) return RegisterOutcome.FAILED
        val currentSettings = settings()
        val resetEpoch = SystemServerCrashGuard.readResetEpoch(currentSettings)
        val attempt = crashGuard.beginAttempt(resetEpoch = resetEpoch, isHotReload = isHotReload)
        if (!attempt.allowed) {
            Log.w(TAG, "CRASH_GUARD_SUPPRESSED all hooks skipped failures=${attempt.state.failures}")
            return RegisterOutcome.SUPPRESSED
        }
        DexFeatureCache.configureRemote(
            runCatching { getRemotePreferences(DexFeatureCache.REMOTE_GROUP) }.getOrNull(),
        )
        var coreResolved = false
        return runCatching {
            val dexopt = InstallDexoptAccess.resolve(loader)
            coreResolved = true
            val deoptClasses = LinkedHashSet<Class<*>>()
            val deferredInstall = registerDeferred(loader, deoptClasses)
            val backgroundAvailable = registerBackground(loader, deoptClasses)
            val registrationAvailable = registerRegistration(loader, deoptClasses)
            val thermalStandbyAvailable = registerThermalStandby(loader, deoptClasses)
            val committing = ThreadLocal<Boolean>()
            val settingsCoalescingAvailable = registerSettingsCoalescing(loader, committing, deoptClasses)
            val intentCopyAvailable = settingsCoalescingAvailable && registerIntentCopy(loader, committing, deoptClasses)
            val listGidsAvailable = registerPackageListGids(loader, deoptClasses)
            hook(dexopt.target).setId("install-dexopt-mode")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val stock = chain.proceed()
                    val settings = settings()
                    val mode = InstallMode.read(settings)
                    if (settings != null) dexopt.restoreCpuAfterBoot(settings)
                    val priority = settings?.let(dexopt::installPriority)
                    if (mode == InstallMode.STOCK && priority == null) stock else {
                        dexopt.adjust(chain.getArg(0), stock, mode, priority, deferredInstall)
                    }
                }
            deoptClasses += dexopt.target.declaringClass
            // system_server 内では登録済みの対象をリフレクションだけでまとめて最適化解除する。
            runCatching {
                InlineDeoptimizer.deoptimizeClasses(
                    this,
                    *deoptClasses.toTypedArray(),
                    onError = { member, error -> Log.w(TAG, "最適化解除に失敗しました: $member", error) },
                )
            }.onFailure { Log.w(TAG, "フック対象クラスの最適化解除に失敗しました", it) }
            deferred = deferredInstall
            currentSettings?.let(dexopt::restoreCpuAfterBoot)
            crashGuard.scheduleHealthy()
            Log.i(TAG, "INSTALL_OPTIMIZATION_HOOK_READY background=$backgroundAvailable deferred=${deferredInstall != null} registration=$registrationAvailable thermalStandby=$thermalStandbyAvailable settingsCoalescing=$settingsCoalescingAvailable listGids=$listGidsAvailable intentCopy=$intentCopyAvailable")
            RegisterOutcome.REGISTERED
        }.getOrElse {
            if (!coreResolved) {
                // コア契約不一致で 1 つもフック登録していない場合は未完了起動として誤計上しない
                crashGuard.markHealthy()
            }
            Log.w(TAG, "Unsupported install dexopt layout", it)
            RegisterOutcome.FAILED
        }
    }

    private fun registerThermalStandby(loader: ClassLoader, deoptClasses: MutableSet<Class<*>>): Boolean = runCatching {
        val dex = InstallDexResolvers.resolveThermalStandby()
        val utility = loader.loadClass(dex?.utilityClass ?: "com.samsung.android.server.pm.install.ThermalInstallThrottlingUtils")
        val target = utility.getDeclaredMethod("getInstallDelayByThermal", Int::class.javaPrimitiveType)
        check(Modifier.isStatic(target.modifiers) && target.returnType == Long::class.javaPrimitiveType)
        hook(target).setId("samsung-install-thermal-standby")
            .setExceptionMode(ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val stock = chain.proceed()
                if (stock !is Long) return@intercept stock
                if (stock > 0 && settings()?.getBoolean(ThermalInstallStandby.KEY, false) == true) {
                    Log.i(TAG, "THERMAL_INSTALL_STANDBY_SKIPPED delayMs=$stock")
                    0L
                } else {
                    stock
                }
            }
        deoptClasses += target.declaringClass
        true
    }.getOrElse {
        Log.w(TAG, "Samsung thermal install standby hook unavailable", it)
        false
    }

    private fun registerPackageListGids(loader: ClassLoader, deoptClasses: MutableSet<Class<*>>): Boolean = runCatching {
        val access = PackageListGids.resolve(loader)
        val scoped = ThreadLocal<PackageListGids.Scope>()
        access.resolveWarmup(loader)?.let { warmup ->
            hook(warmup.validated).setId("prepare-package-list-gid-definitions")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    val session = chain.thisObject
                    if (result == true && session != null &&
                        settings()?.getBoolean(InstallSettingsWrite.KEY, false) == true
                    ) {
                        runCatching { warmup.prepare(session) }
                    }
                    result
                }
            deoptClasses += warmup.validated.declaringClass
        }
        hook(access.writeList).setId("package-list-gid-scope")
            .setExceptionMode(ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                if (settings()?.getBoolean(InstallSettingsWrite.KEY, false) != true) {
                    access.clearHistory()
                    return@intercept chain.proceed()
                }
                val previous = scoped.get()
                val scope = access.Scope()
                scoped.set(scope)
                try {
                    chain.proceed().also { scope.publish() }
                } finally {
                    if (previous == null) scoped.remove() else scoped.set(previous)
                    if (scope.hits > 0) Log.d(TAG, "PACKAGE_LIST_GIDS_REUSED hits=${scope.hits} prior=${scope.previousHits}")
                }
            }
        deoptClasses += access.writeList.declaringClass
        hook(access.getGids).setId("reuse-package-list-gids")
            .setExceptionMode(ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val scope = scoped.get() ?: return@intercept chain.proceed()
                val provider = chain.thisObject ?: return@intercept chain.proceed()
                val uid = chain.getArg(0) as? Int ?: return@intercept chain.proceed()
                scope.get(provider, uid) { chain.proceed() }
            }
        deoptClasses += access.getGids.declaringClass
        true
    }.getOrElse {
        Log.w(TAG, "Package list GID reuse unavailable", it)
        false
    }

    private fun registerIntentCopy(
        loader: ClassLoader,
        committing: ThreadLocal<Boolean>,
        deoptClasses: MutableSet<Class<*>>,
    ): Boolean = runCatching {
        val access = IntentResolverCopy.resolve(loader)
        hook(access.copyFrom).setId("install-intent-copy-from")
            .setExceptionMode(ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                if (committing.get() == true && access.copyAll(chain.thisObject, chain.getArg(0))) {
                    null
                } else {
                    chain.proceed()
                }
            }
        deoptClasses += access.copyFrom.declaringClass
        hook(access.target).setId("install-intent-copy")
            .setExceptionMode(ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                if (committing.get() == true && access.copy(chain.thisObject, chain.getArg(0), chain.getArg(1))) {
                    null
                } else {
                    chain.proceed()
                }
            }
        deoptClasses += access.target.declaringClass
        true
    }.getOrElse {
        Log.d(TAG, "Install intent resolver copy unavailable", it)
        false
    }

    private fun registerSettingsCoalescing(
        loader: ClassLoader,
        committing: ThreadLocal<Boolean>,
        deoptClasses: MutableSet<Class<*>>,
    ): Boolean = runCatching {
        val access = InstallSettingsWrite.resolve(loader)
        val reportedFailure = AtomicBoolean()
        hook(access.commit).setId("install-settings-commit-scope")
            .setExceptionMode(ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                if (settings()?.getBoolean(InstallSettingsWrite.KEY, false) != true) {
                    return@intercept chain.proceed()
                }
                val previous = committing.get()
                committing.set(true)
                try {
                    chain.proceed()
                } finally {
                    if (previous == null) committing.remove() else committing.set(previous)
                }
            }
        deoptClasses += access.commit.declaringClass
        hook(access.write).setId("install-settings-coalescing")
            .setExceptionMode(ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val service = chain.thisObject
                if (committing.get() != true || service == null || chain.getArg(0) != false ||
                    !access.hasPendingWriteOnCommitThread(service)
                ) {
                    return@intercept chain.proceed()
                }
                // 標準のラッパーは同じ再入可能ロックを保持して書き込み処理を呼び、
                // 保留中の全体書き込みも通常の経路で消化する。
                committing.remove()
                try {
                    access.flush.invoke(service, false)
                    Log.i(TAG, "INSTALL_SETTINGS_WRITE_COALESCED")
                    null
                } catch (error: InvocationTargetException) {
                    throw error.cause ?: error
                } catch (error: ReflectiveOperationException) {
                    if (reportedFailure.compareAndSet(false, true)) {
                        Log.w(TAG, "Could not coalesce pending package settings write", error)
                    }
                    chain.proceed()
                } finally {
                    committing.set(true)
                }
            }
        deoptClasses += access.write.declaringClass
        deoptClasses += access.flush.declaringClass
        true
    }.getOrElse {
        Log.w(TAG, "Install settings write coalescing unavailable", it)
        false
    }

    private fun registerRegistration(loader: ClassLoader, deoptClasses: MutableSet<Class<*>>): Boolean = runCatching {
        val dex = InstallDexResolvers.resolveRegistration()
        val session = loader.loadClass(dex?.sessionClass ?: "com.android.server.pm.PackageInstallerSession")
        val begin = session.getDeclaredMethod("commit", IntentSender::class.java, Boolean::class.javaPrimitiveType)
        val helper = loader.loadClass(dex?.helperClass ?: "com.android.server.pm.InstallPackageHelper")
        val register = helper.getDeclaredMethod("commitPackagesLocked", List::class.java, IntArray::class.java)
        check(begin.returnType == Void.TYPE && register.returnType == Void.TYPE)
        val boost = RegistrationBoost()
        fun enabled() = settings()?.getBoolean(RegistrationBoost.KEY, false) == true
        hook(begin).setId("install-registration-load")
            .setExceptionMode(ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                if (enabled()) boost.sample()
                chain.proceed()
            }
        deoptClasses += begin.declaringClass
        hook(register).setId("install-registration-cpus")
            .setExceptionMode(ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                if (enabled()) boost.duringRegistration { chain.proceed() } else chain.proceed()
            }
        deoptClasses += register.declaringClass
        true
    }.getOrElse {
        Log.w(TAG, "Package registration CPU control unavailable", it)
        false
    }

    private fun registerDeferred(loader: ClassLoader, deoptClasses: MutableSet<Class<*>>): DeferredDexopt? = runCatching {
        val access = DeferredArtAccess.resolve(loader)
        val queue = DeferredDexopt(access,
            { InstallMode.read(settings()) == InstallMode.COMPILE_AFTER },
            ::reportDeferredCompilation)
        hook(access.validated).setId("protect-install-from-deferred-dexopt")
            .setExceptionMode(ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val session = chain.thisObject
                val starting = session != null && !access.isCommitted(session) && access.isOrdinarySession(session)
                val result = chain.proceed()
                if (starting && result == true && session != null) {
                    queue.begin(access.sessionId(session)) { access.usesHotReload(session) }
                }
                result
            }
        deoptClasses += access.validated.declaringClass
        hook(access.finish).setId("compile-after-install")
            .setExceptionMode(ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val result = chain.proceed()
                val session = chain.thisObject
                val status = chain.getArg(0) as? Int ?: return@intercept result
                if (session != null) {
                    runCatching {
                        queue.finish(access.sessionId(session), status,
                            { access.isDeferredCandidate(session) }, { access.packageName(session) })
                    }.onFailure { Log.w(TAG, "Could not process completed install session", it) }
                }
                result
            }
        deoptClasses += access.finish.declaringClass
        queue
    }.getOrElse {
        Log.w(TAG, "Post-install compilation layout unsupported", it)
        null
    }

    @SuppressLint("BlockedPrivateApi")
    private fun reportDeferredCompilation(packageName: String, active: Boolean) {
        runCatching {
            val activityThread = Class.forName("android.app.ActivityThread")
            val thread = activityThread.getDeclaredMethod("currentActivityThread").invoke(null)
            val context = activityThread.getDeclaredMethod("getSystemContext").invoke(thread) as Context
            context.sendBroadcast(Intent(DeferredCompileReceiver.ACTION)
                .setClassName(BuildConfig.APPLICATION_ID,
                    "${BuildConfig.APPLICATION_ID}.DeferredCompileReceiver")
                .putExtra(DeferredCompileReceiver.PACKAGE, packageName)
                .putExtra(DeferredCompileReceiver.ACTIVE, active))
        }.onFailure { Log.w(TAG, "Could not report deferred compilation", it) }
    }

    private fun registerBackground(loader: ClassLoader, deoptClasses: MutableSet<Class<*>>): Boolean = runCatching {
        val layout = BackgroundDexoptAccess.resolve(loader)
        hook(layout.target).setId("automatic-background-dexopt")
            .setExceptionMode(ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val original = chain.proceed()
                if (original == null || chain.getArg(1) != "bg-dexopt" ||
                    InstallMode.read(settings()) != InstallMode.NO_PRECOMPILE
                ) {
                    original
                } else {
                    runCatching { layout.withoutPackages(original) }.getOrDefault(original)
                }
            }
        deoptClasses += layout.target.declaringClass
        true
    }.getOrElse {
        Log.w(TAG, "Background dexopt layout unsupported", it)
        false
    }
}

internal class InstallDexoptAccess private constructor(
    val target: Method,
    private val installArgs: Field,
    private val packageName: Field?,
    private val explicitFilter: Field,
    private val sessionId: Field?,
    private val reason: Method,
    private val compilerFilter: Method,
    private val priority: Method,
    private val setPriority: Method,
    private val systemProperty: Method?,
    private val setSystemProperty: Method?,
    private val toBuilder: Method,
    private val setCompilerFilter: Method,
    private val build: Method,
) {
    private val appliedLogged = AtomicBoolean()
    private val failureLogged = AtomicBoolean()
    @Volatile private var nextBootRestore = 0L

    fun restoreCpuAfterBoot(settings: SharedPreferences) {
        val now = SystemClock.elapsedRealtime()
        if (now < nextBootRestore) return
        synchronized(this) {
            if (now < nextBootRestore) return
            // フレームワークによっては初回のロック解除後に設定を取得できるようになる。
            nextBootRestore = if (now < TimeUnit.MINUTES.toMillis(15)) now + 5_000 else Long.MAX_VALUE
            val get = systemProperty ?: return
            val set = setSystemProperty ?: return
            runCatching {
                val route = CpuRouting.persistedRoute(settings) ?: return
                val boot = File("/proc/sys/kernel/random/boot_id").readText().trim()
                val online = CpuProfiles.cpuIds(File("/sys/devices/system/cpu/online").readText().trim())
                val restored = route.restore(boot, online, { get.invoke(null, it) as String }, { name, value ->
                    set.invoke(null, name, value)
                })
                nextBootRestore = Long.MAX_VALUE
                if (restored) Log.i(TAG, "INSTALL_OPTIMIZATION_CPU_RESTORED")
            }.onFailure { Log.w(TAG, "Could not restore compilation CPU limits", it) }
        }
    }

    fun installPriority(settings: SharedPreferences): Int? {
        val prop = systemProperty ?: return null
        return runCatching {
            CpuRouting.installPriority(settings) { prop.invoke(null, it) as? String }
        }.getOrNull()
    }

    fun adjust(request: Any?, stock: Any?, mode: InstallMode, cpuPriority: Int?, deferred: DeferredDexopt?): Any? {
        if (request == null || stock == null) return stock
        return runCatching {
            val args = installArgs.get(request) ?: return stock
            val cause = reason.invoke(stock) as String
            val filter = compilerFilter.invoke(stock) as String
            // Vector が再読み込みできるように、DexPilot 自身の更新は遅延キューから除外する。
            val preferred = if (mode == InstallMode.COMPILE_AFTER &&
                packageName?.get(request) == BuildConfig.APPLICATION_ID
            ) null else mode.filter(explicitFilter.get(args) as String?, cause, filter)
            val defer = mode == InstallMode.COMPILE_AFTER && preferred == "skip"
            val id = if (defer) sessionId?.getInt(request) else null
            val newFilter = preferred?.takeIf { !defer || (id != null && id > 0 && deferred != null) }
            val routedPriority = cpuPriority?.takeIf {
                (cause == "install" || cause.startsWith("install-")) &&
                    (newFilter ?: filter) != "skip" && priority.invoke(stock) != it
            }

            val adjusted = if ((newFilter == null || newFilter == filter) && routedPriority == null) {
                stock
            } else {
                val builder = toBuilder.invoke(stock)
                if (newFilter != null) setCompilerFilter.invoke(builder, newFilter)
                if (routedPriority != null) setPriority.invoke(builder, routedPriority)
                build.invoke(builder) ?: return stock
            }
            if (defer && newFilter != null && (id == null || deferred?.remember(id) != true)) return stock
            if ((adjusted !== stock || defer && newFilter != null) && appliedLogged.compareAndSet(false, true)) {
                Log.i(TAG, "INSTALL_OPTIMIZATION_DEXOPT filter=${newFilter ?: filter} priority=$routedPriority")
            }
            adjusted
        }.getOrElse {
            if (failureLogged.compareAndSet(false, true)) {
                Log.w(TAG, "Could not adjust install dexopt parameters", it)
            }
            stock
        }
    }

    companion object {
        @SuppressLint("PrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
        fun resolve(loader: ClassLoader): InstallDexoptAccess {
            val dex = InstallDexResolvers.resolveInstallDexopt()
            val request = loader.loadClass(dex?.requestClass ?: "com.android.server.pm.InstallRequest")
            val helper = loader.loadClass(dex?.helperClass ?: "com.android.server.pm.DexOptHelper")
            val target = helper.getDeclaredMethod("getDexoptParamsByInstallRequest", request)
            val params = target.returnType
            check(params.name == "com.android.server.art.model.DexoptParams")
            val args = request.getDeclaredField("mInstallArgs").apply { isAccessible = true }
            check(args.type.name == "com.android.server.pm.InstallArgs")
            val explicit = args.type.getDeclaredField("mDexoptCompilerFilter").apply { isAccessible = true }
            check(explicit.type == String::class.java)
            val packageName = runCatching {
                request.getDeclaredField("mName").apply { isAccessible = true }
                    .takeIf { it.type == String::class.java }
            }.getOrNull()
            val sessionId = runCatching {
                request.getDeclaredField("mSessionId").apply { isAccessible = true }
                    .takeIf { it.type == Integer.TYPE }
            }.getOrNull()
            val reason = params.getMethod("getReason")
            val filter = params.getMethod("getCompilerFilter")
            check(reason.returnType == String::class.java && filter.returnType == String::class.java)
            val toBuilder = params.getMethod("toBuilder")
            val builder = toBuilder.returnType
            val setFilter = builder.getMethod("setCompilerFilter", String::class.java)
            val priority = params.getMethod("getPriorityClass")
            val setPriority = builder.getMethod("setPriorityClass", Integer.TYPE)
            val build = builder.getMethod("build")
            val property = runCatching {
                loader.loadClass("android.os.SystemProperties").getMethod("get", String::class.java)
            }.getOrNull()
            val propertySetter = runCatching {
                property?.declaringClass?.getMethod("set", String::class.java, String::class.java)
            }.getOrNull()
            check(priority.returnType == Integer.TYPE)
            check(setFilter.returnType == builder && setPriority.returnType == builder && build.returnType == params)
            return InstallDexoptAccess(
                target, args, packageName, explicit, sessionId, reason, filter, priority, setPriority, property, propertySetter,
                toBuilder, setFilter, build,
            )
        }
    }
}

internal class BackgroundDexoptAccess private constructor(
    val target: Method,
    private val getDexoptParams: Method,
    private val constructor: Constructor<*>,
    private val build: Method,
) {
    fun withoutPackages(original: Any): Any =
        build.invoke(constructor.newInstance(emptyList<String>(), getDexoptParams.invoke(original))) ?: original

    companion object {
        fun resolve(loader: ClassLoader): BackgroundDexoptAccess {
            val dex = InstallDexResolvers.resolveArtManager()
            val art = loader.loadClass(dex?.artClass ?: "com.android.server.art.ArtManagerLocal")
            val snapshot = loader.loadClass("com.android.server.pm.PackageManagerLocal\$FilteredSnapshot")
            val target = art.getMethod("getBatchDexoptParams", snapshot, String::class.java, CancellationSignal::class.java)
            val batch = target.returnType
            val batchName = dex?.batchParamsClass ?: "com.android.server.art.model.BatchDexoptParams"
            check(batch.name == batchName)
            val getDexoptParams = batch.getMethod("getDexoptParams")
            val builder = loader.loadClass("$batchName\$Builder")
            val constructor = builder.getConstructor(List::class.java, getDexoptParams.returnType)
            val build = builder.getMethod("build")
            check(build.returnType == batch)
            return BackgroundDexoptAccess(target, getDexoptParams, constructor, build)
        }
    }
}

internal const val TAG = "InstallOptimization"
