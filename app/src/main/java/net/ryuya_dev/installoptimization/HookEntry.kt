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
import dev.ryuya.xposedkit.HookTransaction
import dev.ryuya.xposedkit.HotReloadGate
import dev.ryuya.xposedkit.InlineDeoptimizer
import dev.ryuya.xposedkit.PendingOldHooks
import dev.ryuya.xposedkit.ProcessGuards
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

internal class HotReloadCoordinator(
    private val reloadGate: HotReloadGate,
    private val hostLoaderProvider: () -> ClassLoader?,
    private val allowDeferredReload: () -> Boolean,
    private val cancelDeferredReloadFreeze: () -> Unit,
) {
    fun prepareHotReload(saveLoader: (ClassLoader) -> Unit): Boolean {
        val loader = hostLoaderProvider() ?: return false
        if (!allowDeferredReload()) return false
        var retired = false
        try {
            retired = reloadGate.tryRetire { saveLoader(loader) }
            return retired
        } finally {
            // フック実行中の拒否と、引き継ぎ情報の保存失敗のどちらでも受付を再開する。
            if (!retired) cancelDeferredReloadFreeze()
        }
    }
}

class HookEntry : XposedModule() {
    private val crashGuard = SystemServerCrashGuard(
        onStateReported = { state -> DexFeatureCache.reportCrashGuardAsync(state) },
    )
    @Volatile private var hostLoader: ClassLoader? = null
    @Volatile private var preferences: SharedPreferences? = null
    @Volatile private var deferred: DeferredDexopt? = null
    private val reloadGate = HotReloadGate { error -> Log.w(TAG, "HOT_RELOAD_RETIRE_CLEANUP_FAILED", error) }
    private val pendingOldHooks = PendingOldHooks { error -> Log.w(TAG, "OLD_HOOK_UNHOOK_FAILED", error) }
    private val reloadCoordinator = HotReloadCoordinator(
        reloadGate = reloadGate,
        hostLoaderProvider = { hostLoader },
        allowDeferredReload = { deferred?.allowReload() != false },
        cancelDeferredReloadFreeze = { deferred?.cancelReloadFreeze() },
    )

    init {
        // 登録の逆順で実行されるため、状態の報告元を止めてから報告先を解放する。
        reloadGate.addRetireAction { pendingOldHooks.unhookAll() }
        reloadGate.addRetireAction { deferred?.shutdown() }
        reloadGate.addRetireAction { DexFeatureCache.shutdown() }
        reloadGate.addRetireAction { crashGuard.shutdown() }
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        hostLoader = param.classLoader
        register(param.classLoader, isHotReload = false)
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean =
        reloadCoordinator.prepareHotReload(param::setSavedInstanceState)

    override fun onHotReloaded(param: HotReloadedParam) {
        if (!ProcessGuards.isEligibleSystemProcess(param.processName, param.isSystemServer)) return
        pendingOldHooks.track(param.oldHookHandles)
        val loader = param.savedInstanceState as? ClassLoader
        if (loader == null) {
            pendingOldHooks.unhookAll()
            return
        }
        hostLoader = loader
        val outcome = pendingOldHooks.unhookAfter { register(loader, isHotReload = true) }
        if (outcome == RegisterOutcome.REGISTERED) {
            Log.i(TAG, "ONEUI_MODS_HOT_RELOAD package=${BuildConfig.APPLICATION_ID} version=${BuildConfig.VERSION_CODE} pid=${Process.myPid()}")
        }
    }

    private enum class RegisterOutcome { REGISTERED, SUPPRESSED, FAILED }

    private fun settings(): SharedPreferences? = runCatching {
        preferences ?: getRemotePreferences(InstallMode.GROUP).also { preferences = it }
    }.getOrNull()

    private fun newHookTransaction() = HookTransaction { error ->
        Log.w(TAG, "HOOK_TRANSACTION_ROLLBACK_FAILED", error)
    }

    /** 機能内の登録がすべて成功したときだけ、フックと最適化解除対象を親に引き継ぐ。 */
    private fun <T> registerFeature(
        transaction: HookTransaction,
        deoptClasses: MutableSet<Class<*>>,
        install: (HookTransaction, MutableSet<Class<*>>) -> T,
    ): Result<T> {
        val subTx = newHookTransaction()
        val targets = linkedSetOf<Class<*>>()
        return runCatching { install(subTx, targets) }
            .onFailure { subTx.rollback() }
            .onSuccess {
                subTx.commit().forEach(transaction::addHook)
                deoptClasses += targets
            }
    }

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
        reloadGate.track()
        // 登録中のワーカーがまだ解放対象に含まれない間も、次の世代への交代を防ぐ。
        return reloadGate.runOrBypass({ RegisterOutcome.FAILED }) {
            registerHooks(loader, currentSettings)
        }
    }

    private fun registerHooks(loader: ClassLoader, currentSettings: SharedPreferences?): RegisterOutcome {
        val transaction = newHookTransaction()
        var coreResolved = false
        return runCatching {
            DexFeatureCache.configureRemote(
                runCatching { getRemotePreferences(DexFeatureCache.REMOTE_GROUP) }.getOrNull(),
            )
            val dexopt = InstallDexoptAccess.resolve(loader)
            coreResolved = true
            val deoptClasses = LinkedHashSet<Class<*>>()
            val deferredInstall = registerDeferred(loader, transaction, deoptClasses)
            val backgroundAvailable = registerBackground(loader, transaction, deoptClasses)
            val registrationAvailable = registerRegistration(loader, transaction, deoptClasses)
            val thermalStandbyAvailable = registerThermalStandby(loader, transaction, deoptClasses)
            val committing = ThreadLocal<Boolean>()
            val settingsCoalescingAvailable = registerSettingsCoalescing(loader, committing, transaction, deoptClasses)
            val intentCopyAvailable = settingsCoalescingAvailable &&
                registerIntentCopy(loader, committing, transaction, deoptClasses)
            val listGidsAvailable = registerPackageListGids(loader, transaction, deoptClasses)
            transaction.addHook(
                hook(dexopt.target).setId("install-dexopt-mode")
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        reloadGate.invoke(chain) {
                            val stock = chain.proceed()
                            val settings = settings()
                            val mode = InstallMode.read(settings)
                            if (settings != null) dexopt.restoreCpuAfterBoot(settings)
                            val priority = settings?.let(dexopt::installPriority)
                            if (mode == InstallMode.STOCK && priority == null) stock else {
                                dexopt.adjust(chain.getArg(0), stock, mode, priority, deferredInstall)
                            }
                        }
                    },
            )
            deoptClasses += dexopt.target.declaringClass
            // system_server 内では登録済みの対象をリフレクションだけでまとめて最適化解除する。
            runCatching {
                InlineDeoptimizer.deoptimizeClasses(
                    this,
                    *deoptClasses.toTypedArray(),
                    onError = { member, error -> Log.w(TAG, "最適化解除に失敗しました: $member", error) },
                )
            }.onFailure { Log.w(TAG, "フック対象クラスの最適化解除に失敗しました", it) }
            transaction.commit()
            deferred = deferredInstall
            currentSettings?.let(dexopt::restoreCpuAfterBoot)
            crashGuard.scheduleHealthy()
            Log.i(TAG, "INSTALL_OPTIMIZATION_HOOK_READY background=$backgroundAvailable deferred=${deferredInstall != null} registration=$registrationAvailable thermalStandby=$thermalStandbyAvailable settingsCoalescing=$settingsCoalescingAvailable listGids=$listGidsAvailable intentCopy=$intentCopyAvailable")
            RegisterOutcome.REGISTERED
        }.getOrElse {
            transaction.rollback()
            // 確定後の起動処理で失敗した場合も、フックと遅延コンパイル用ワーカーを解放する。
            transaction.releaseAll()
            deferred = null
            if (!coreResolved) {
                // コア契約不一致で 1 つもフック登録していない場合は未完了起動として誤計上しない
                crashGuard.markHealthy()
            }
            Log.w(TAG, "Unsupported install dexopt layout", it)
            RegisterOutcome.FAILED
        }
    }

    private fun registerThermalStandby(
        loader: ClassLoader,
        transaction: HookTransaction,
        deoptClasses: MutableSet<Class<*>>,
    ): Boolean = registerFeature(transaction, deoptClasses) { subTx, targets ->
        val dex = InstallDexResolvers.resolveThermalStandby()
        val utility = loader.loadClass(dex?.utilityClass ?: "com.samsung.android.server.pm.install.ThermalInstallThrottlingUtils")
        val target = utility.getDeclaredMethod("getInstallDelayByThermal", Int::class.javaPrimitiveType)
        check(Modifier.isStatic(target.modifiers) && target.returnType == Long::class.javaPrimitiveType)
        subTx.addHook(
            hook(target).setId("samsung-install-thermal-standby")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    reloadGate.invoke(chain) {
                        val stock = chain.proceed()
                        if (stock !is Long) return@invoke stock
                        if (stock > 0 && settings()?.getBoolean(ThermalInstallStandby.KEY, false) == true) {
                            Log.i(TAG, "THERMAL_INSTALL_STANDBY_SKIPPED delayMs=$stock")
                            0L
                        } else {
                            stock
                        }
                    }
                },
        )
        targets += target.declaringClass
        true
    }.getOrElse {
        Log.w(TAG, "Samsung thermal install standby hook unavailable", it)
        false
    }

    private fun registerPackageListGids(
        loader: ClassLoader,
        transaction: HookTransaction,
        deoptClasses: MutableSet<Class<*>>,
    ): Boolean = registerFeature(transaction, deoptClasses) { subTx, targets ->
        val access = PackageListGids.resolve(loader)
        val scoped = ThreadLocal<PackageListGids.Scope>()
        access.resolveWarmup(loader)?.let { warmup ->
            subTx.addHook(
                hook(warmup.validated).setId("prepare-package-list-gid-definitions")
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        reloadGate.invoke(chain) {
                            val result = chain.proceed()
                            val session = chain.thisObject
                            if (result == true && session != null &&
                                settings()?.getBoolean(InstallSettingsWrite.KEY, false) == true
                            ) {
                                runCatching { warmup.prepare(session) }
                            }
                            result
                        }
                    },
            )
            targets += warmup.validated.declaringClass
        }
        subTx.addHook(
            hook(access.writeList).setId("package-list-gid-scope")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    reloadGate.invoke(chain) {
                        if (settings()?.getBoolean(InstallSettingsWrite.KEY, false) != true) {
                            access.clearHistory()
                            return@invoke chain.proceed()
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
                },
        )
        targets += access.writeList.declaringClass
        subTx.addHook(
            hook(access.getGids).setId("reuse-package-list-gids")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    reloadGate.invoke(chain) {
                        val scope = scoped.get() ?: return@invoke chain.proceed()
                        val provider = chain.thisObject ?: return@invoke chain.proceed()
                        val uid = chain.getArg(0) as? Int ?: return@invoke chain.proceed()
                        scope.get(provider, uid) { chain.proceed() }
                    }
                },
        )
        targets += access.getGids.declaringClass
        true
    }.getOrElse {
        Log.w(TAG, "Package list GID reuse unavailable", it)
        false
    }

    private fun registerIntentCopy(
        loader: ClassLoader,
        committing: ThreadLocal<Boolean>,
        transaction: HookTransaction,
        deoptClasses: MutableSet<Class<*>>,
    ): Boolean = registerFeature(transaction, deoptClasses) { subTx, targets ->
        val access = IntentResolverCopy.resolve(loader)
        subTx.addHook(
            hook(access.copyFrom).setId("install-intent-copy-from")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    reloadGate.invoke(chain) {
                        if (committing.get() == true && access.copyAll(chain.thisObject, chain.getArg(0))) {
                            null
                        } else {
                            chain.proceed()
                        }
                    }
                },
        )
        targets += access.copyFrom.declaringClass
        subTx.addHook(
            hook(access.target).setId("install-intent-copy")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    reloadGate.invoke(chain) {
                        if (committing.get() == true && access.copy(chain.thisObject, chain.getArg(0), chain.getArg(1))) {
                            null
                        } else {
                            chain.proceed()
                        }
                    }
                },
        )
        targets += access.target.declaringClass
        true
    }.getOrElse {
        Log.d(TAG, "Install intent resolver copy unavailable", it)
        false
    }

    private fun registerSettingsCoalescing(
        loader: ClassLoader,
        committing: ThreadLocal<Boolean>,
        transaction: HookTransaction,
        deoptClasses: MutableSet<Class<*>>,
    ): Boolean = registerFeature(transaction, deoptClasses) { subTx, targets ->
        val access = InstallSettingsWrite.resolve(loader)
        val reportedFailure = AtomicBoolean()
        subTx.addHook(
            hook(access.commit).setId("install-settings-commit-scope")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    reloadGate.invoke(chain) {
                        if (settings()?.getBoolean(InstallSettingsWrite.KEY, false) != true) {
                            return@invoke chain.proceed()
                        }
                        val previous = committing.get()
                        committing.set(true)
                        try {
                            chain.proceed()
                        } finally {
                            if (previous == null) committing.remove() else committing.set(previous)
                        }
                    }
                },
        )
        targets += access.commit.declaringClass
        subTx.addHook(
            hook(access.write).setId("install-settings-coalescing")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    reloadGate.invoke(chain) {
                        val service = chain.thisObject
                        if (committing.get() != true || service == null || chain.getArg(0) != false ||
                            !access.hasPendingWriteOnCommitThread(service)
                        ) {
                            return@invoke chain.proceed()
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
                },
        )
        targets += access.write.declaringClass
        targets += access.flush.declaringClass
        true
    }.getOrElse {
        Log.w(TAG, "Install settings write coalescing unavailable", it)
        false
    }

    private fun registerRegistration(
        loader: ClassLoader,
        transaction: HookTransaction,
        deoptClasses: MutableSet<Class<*>>,
    ): Boolean = registerFeature(transaction, deoptClasses) { subTx, targets ->
        val dex = InstallDexResolvers.resolveRegistration()
        val session = loader.loadClass(dex?.sessionClass ?: "com.android.server.pm.PackageInstallerSession")
        val begin = session.getDeclaredMethod("commit", IntentSender::class.java, Boolean::class.javaPrimitiveType)
        val helper = loader.loadClass(dex?.helperClass ?: "com.android.server.pm.InstallPackageHelper")
        val register = helper.getDeclaredMethod("commitPackagesLocked", List::class.java, IntArray::class.java)
        check(begin.returnType == Void.TYPE && register.returnType == Void.TYPE)
        val boost = RegistrationBoost()
        fun enabled() = settings()?.getBoolean(RegistrationBoost.KEY, false) == true
        subTx.addHook(
            hook(begin).setId("install-registration-load")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    reloadGate.invoke(chain) {
                        if (enabled()) boost.sample()
                        chain.proceed()
                    }
                },
        )
        targets += begin.declaringClass
        subTx.addHook(
            hook(register).setId("install-registration-cpus")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    reloadGate.invoke(chain) {
                        if (enabled()) boost.duringRegistration { chain.proceed() } else chain.proceed()
                    }
                },
        )
        targets += register.declaringClass
        true
    }.getOrElse {
        Log.w(TAG, "Package registration CPU control unavailable", it)
        false
    }

    private fun registerDeferred(
        loader: ClassLoader,
        transaction: HookTransaction,
        deoptClasses: MutableSet<Class<*>>,
    ): DeferredDexopt? = registerFeature(transaction, deoptClasses) { subTx, targets ->
        val access = DeferredArtAccess.resolve(loader)
        val queue = DeferredDexopt(
            access,
            { InstallMode.read(settings()) == InstallMode.COMPILE_AFTER },
            ::reportDeferredCompilation,
        )
        subTx.addCleanup { queue.shutdown() }
        subTx.addHook(
            hook(access.validated).setId("protect-install-from-deferred-dexopt")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    reloadGate.invoke(chain) {
                        val session = chain.thisObject
                        val starting = session != null && !access.isCommitted(session) && access.isOrdinarySession(session)
                        val result = chain.proceed()
                        if (starting && result == true && session != null) {
                            queue.begin(access.sessionId(session)) { access.usesHotReload(session) }
                        }
                        result
                    }
                },
        )
        targets += access.validated.declaringClass
        subTx.addHook(
            hook(access.finish).setId("compile-after-install")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    reloadGate.invoke(chain) {
                        val result = chain.proceed()
                        val session = chain.thisObject
                        val status = chain.getArg(0) as? Int ?: return@invoke result
                        if (session != null) {
                            runCatching {
                                queue.finish(access.sessionId(session), status,
                                    { access.isDeferredCandidate(session) }, { access.packageName(session) })
                            }.onFailure { Log.w(TAG, "Could not process completed install session", it) }
                        }
                        result
                    }
                },
        )
        targets += access.finish.declaringClass
        transaction.addCleanup { queue.shutdown() }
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

    private fun registerBackground(
        loader: ClassLoader,
        transaction: HookTransaction,
        deoptClasses: MutableSet<Class<*>>,
    ): Boolean = registerFeature(transaction, deoptClasses) { subTx, targets ->
        val layout = BackgroundDexoptAccess.resolve(loader)
        subTx.addHook(
            hook(layout.target).setId("automatic-background-dexopt")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    reloadGate.invoke(chain) {
                        val original = chain.proceed()
                        if (original == null || chain.getArg(1) != "bg-dexopt" ||
                            InstallMode.read(settings()) != InstallMode.NO_PRECOMPILE
                        ) {
                            original
                        } else {
                            runCatching { layout.withoutPackages(original) }.getOrDefault(original)
                        }
                    }
                },
        )
        targets += layout.target.declaringClass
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
