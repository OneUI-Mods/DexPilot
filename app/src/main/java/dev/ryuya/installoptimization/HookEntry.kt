package dev.ryuya.installoptimization

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.os.Build
import android.os.CancellationSignal
import android.os.Process
import android.util.Log
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

class HookEntry : XposedModule() {
    @Volatile private var hostLoader: ClassLoader? = null
    @Volatile private var preferences: SharedPreferences? = null
    @Volatile private var deferred: DeferredDexopt? = null

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        hostLoader = param.classLoader
        register(param.classLoader)
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        val loader = hostLoader ?: return false
        if (deferred?.allowReload() == false) return false
        param.setSavedInstanceState(loader)
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        if (!param.isSystemServer) return
        val loader = param.savedInstanceState as? ClassLoader ?: return
        hostLoader = loader
        if (register(loader)) {
            param.oldHookHandles.forEach { it.unhook() }
            Log.i(TAG, "ONEUI_MODS_HOT_RELOAD package=${BuildConfig.APPLICATION_ID} version=${BuildConfig.VERSION_CODE} pid=${Process.myPid()}")
        }
    }

    private fun settings(): SharedPreferences? = runCatching {
        preferences ?: getRemotePreferences(InstallMode.GROUP).also { preferences = it }
    }.getOrNull()

    private fun register(loader: ClassLoader): Boolean {
        if (!Build.MANUFACTURER.equals("samsung", ignoreCase = true)) return false
        return runCatching {
            val dexopt = InstallDexoptAccess.resolve(loader)
            val deferredInstall = registerDeferred(loader)
            val backgroundAvailable = registerBackground(loader)
            hook(dexopt.target).setId("install-dexopt-mode")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val stock = chain.proceed()
                    val settings = settings()
                    val mode = InstallMode.read(settings)
                    val priority = settings?.let(dexopt::installPriority)
                    if (mode == InstallMode.STOCK && priority == null) stock else {
                        dexopt.adjust(chain.getArg(0), stock, mode, priority, deferredInstall)
                    }
                }
            deferred = deferredInstall
            Log.i(TAG, "INSTALL_OPTIMIZATION_HOOK_READY background=$backgroundAvailable deferred=${deferredInstall != null}")
            true
        }.getOrElse {
            Log.w(TAG, "Unsupported install dexopt layout", it)
            false
        }
    }

    private fun registerDeferred(loader: ClassLoader): DeferredDexopt? = runCatching {
        val access = DeferredArtAccess.resolve(loader)
        val queue = DeferredDexopt(access) { InstallMode.read(settings()) == InstallMode.COMPILE_AFTER }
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
        queue
    }.getOrElse {
        Log.w(TAG, "Post-install compilation layout unsupported", it)
        null
    }

    private fun registerBackground(loader: ClassLoader): Boolean = runCatching {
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
        true
    }.getOrElse {
        Log.w(TAG, "Background dexopt layout unsupported", it)
        false
    }
}

internal class InstallDexoptAccess private constructor(
    val target: Method,
    private val installArgs: Field,
    private val explicitFilter: Field,
    private val sessionId: Field?,
    private val reason: Method,
    private val compilerFilter: Method,
    private val priority: Method,
    private val setPriority: Method,
    private val systemProperty: Method?,
    private val toBuilder: Method,
    private val setCompilerFilter: Method,
    private val build: Method,
) {
    private val appliedLogged = AtomicBoolean()
    private val failureLogged = AtomicBoolean()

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
            val preferred = mode.filter(explicitFilter.get(args) as String?, cause, filter)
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
            val request = loader.loadClass("com.android.server.pm.InstallRequest")
            val helper = loader.loadClass("com.android.server.pm.DexOptHelper")
            val target = helper.getDeclaredMethod("getDexoptParamsByInstallRequest", request)
            val params = target.returnType
            check(params.name == "com.android.server.art.model.DexoptParams")
            val args = request.getDeclaredField("mInstallArgs").apply { isAccessible = true }
            check(args.type.name == "com.android.server.pm.InstallArgs")
            val explicit = args.type.getDeclaredField("mDexoptCompilerFilter").apply { isAccessible = true }
            check(explicit.type == String::class.java)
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
            check(priority.returnType == Integer.TYPE)
            check(setFilter.returnType == builder && setPriority.returnType == builder && build.returnType == params)
            return InstallDexoptAccess(
                target, args, explicit, sessionId, reason, filter, priority, setPriority, property,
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
            val art = loader.loadClass("com.android.server.art.ArtManagerLocal")
            val snapshot = loader.loadClass("com.android.server.pm.PackageManagerLocal\$FilteredSnapshot")
            val target = art.getMethod("getBatchDexoptParams", snapshot, String::class.java, CancellationSignal::class.java)
            val batch = target.returnType
            check(batch.name == "com.android.server.art.model.BatchDexoptParams")
            val getDexoptParams = batch.getMethod("getDexoptParams")
            val builder = loader.loadClass("com.android.server.art.model.BatchDexoptParams\$Builder")
            val constructor = builder.getConstructor(List::class.java, getDexoptParams.returnType)
            val build = builder.getMethod("build")
            check(build.returnType == batch)
            return BackgroundDexoptAccess(target, getDexoptParams, constructor, build)
        }
    }
}

internal const val TAG = "InstallOptimization"
