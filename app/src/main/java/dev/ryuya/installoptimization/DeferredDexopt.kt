package dev.ryuya.installoptimization

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class DeferredDexopt(
    private val art: DeferredArtAccess,
    private val enabled: () -> Boolean,
) {
    private val worker = ScheduledThreadPoolExecutor(1) { task ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            task.run()
        }, "InstallOptimization-dexopt").apply { isDaemon = true }
    }.apply {
        setKeepAliveTime(2, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }
    private val pending = DeferredSessions()
    private var jobs = 0
    private var frozenUntil = 0L

    @Synchronized
    fun remember(id: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        return now >= frozenUntil && pending.remember(id, now)
    }

    @Synchronized
    fun finish(id: Int, status: Int, candidate: () -> Boolean, packageName: () -> String?) {
        val eligible = status == INSTALL_SUCCEEDED && SystemClock.uptimeMillis() >= frozenUntil && enabled()
        if (!pending.finish(id, eligible, eligible && candidate())) return
        val name = packageName()?.takeIf { it.isNotBlank() } ?: return
        jobs++
        try {
            worker.schedule({
                try {
                    if (enabled()) {
                        art.compile(name)
                        Log.i(TAG, "INSTALL_OPTIMIZATION_DEFERRED_FINISHED")
                    }
                } catch (error: Exception) {
                    Log.w(TAG, "Deferred compilation failed", error)
                } finally {
                    synchronized(this) { jobs-- }
                }
            }, 400, TimeUnit.MILLISECONDS)
        } catch (error: RuntimeException) {
            jobs--
            throw error
        }
    }

    @Synchronized
    fun allowReload(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (jobs != 0 || pending.hasActive(now)) return false
        frozenUntil = now + 10_000
        return true
    }

    private companion object {
        const val INSTALL_SUCCEEDED = 1
    }
}

internal class DeferredSessions {
    private val marked = LinkedHashMap<Int, Long>()
    private val finished = LinkedHashSet<Int>()

    fun remember(id: Int, now: Long): Boolean {
        hasActive(now)
        if (id <= 0 || id in finished || (id !in marked && marked.size >= 2048)) return false
        marked[id] = now
        return true
    }

    fun finish(id: Int, succeeded: Boolean, allowUntracked: Boolean = false): Boolean {
        val tracked = marked.remove(id) != null
        if (id <= 0 || (!tracked && !allowUntracked) || !finished.add(id)) return false
        if (finished.size > 4096) finished.remove(finished.first())
        return succeeded
    }

    fun hasActive(now: Long): Boolean {
        marked.entries.removeIf { now - it.value > TimeUnit.MINUTES.toMillis(20) }
        return marked.isNotEmpty()
    }
}

internal class DeferredArtAccess private constructor(
    val finish: Method,
    private val id: Field,
    private val getPackageName: Method,
    private val isApex: Method,
    private val isStaged: Method,
    private val committed: Field,
    private val sessionParams: Field,
    private val explicitFilter: Field?,
    private val getManager: Method,
    private val pmClass: Class<*>,
    private val artClass: Class<*>,
    private val snapshot: Method,
    private val dexoptPackage: Method,
    private val finalStatus: Method,
    private val successfulDexoptStatuses: Set<Int>,
    private val params: Any,
) {
    fun sessionId(session: Any): Int = id.getInt(session)
    fun packageName(session: Any): String? = getPackageName.invoke(session) as String?

    fun isDeferredCandidate(session: Any): Boolean = runCatching {
        val filter = explicitFilter ?: return false
        (committed.get(session) as AtomicBoolean).get() &&
            isApex.invoke(session) == false && isStaged.invoke(session) == false &&
            filter.get(sessionParams.get(session)) == null
    }.getOrDefault(false)

    fun compile(packageName: String) {
        val pm = checkNotNull(getManager.invoke(null, pmClass))
        val art = checkNotNull(getManager.invoke(null, artClass))
        (snapshot.invoke(pm) as AutoCloseable).use { fresh ->
            val result = checkNotNull(dexoptPackage.invoke(art, fresh, packageName, params))
            val status = finalStatus.invoke(result) as Int
            check(status in successfulDexoptStatuses) { "ART status $status" }
        }
    }

    companion object {
        @SuppressLint("PrivateApi")
        fun resolve(loader: ClassLoader): DeferredArtAccess {
            val session = loader.loadClass("com.android.server.pm.PackageInstallerSession")
            val id = session.getDeclaredField("sessionId").apply { isAccessible = true }
            check(id.type == Integer.TYPE)
            val finish = session.getDeclaredMethod("dispatchSessionFinished", Integer.TYPE, String::class.java, Bundle::class.java)
            check(finish.returnType == Void.TYPE)
            val getPackageName = session.getMethod("getPackageName")
            check(getPackageName.returnType == String::class.java)
            val isApex = session.getMethod("isApexSession")
            val isStaged = session.getMethod("isStaged")
            val committed = session.getDeclaredField("mCommitted").apply { isAccessible = true }
            check(committed.type == AtomicBoolean::class.java)
            val sessionParams = session.getDeclaredField("params").apply { isAccessible = true }
            val explicitFilter = runCatching {
                sessionParams.type.getDeclaredField("dexoptCompilerFilter").apply { isAccessible = true }
                    .takeIf { it.type == String::class.java }
            }.getOrNull()
            val registry = loader.loadClass("com.android.server.LocalManagerRegistry")
            val getManager = registry.getMethod("getManager", Class::class.java)
            val pm = loader.loadClass("com.android.server.pm.PackageManagerLocal")
            val snapshot = pm.getMethod("withFilteredSnapshot")
            check(AutoCloseable::class.java.isAssignableFrom(snapshot.returnType))
            val art = loader.loadClass("com.android.server.art.ArtManagerLocal")
            val params = loader.loadClass("com.android.server.art.model.DexoptParams")
            val builder = loader.loadClass("com.android.server.art.model.DexoptParams\$Builder")
            val dexoptPackage = art.getMethod("dexoptPackage", snapshot.returnType, String::class.java, params)
            val result = dexoptPackage.returnType
            val finalStatus = result.getMethod("getFinalStatus")
            val successes = setOf(result.getField("DEXOPT_SKIPPED").getInt(null), result.getField("DEXOPT_PERFORMED").getInt(null))
            val flags = loader.loadClass("com.android.server.art.model.ArtFlags")
            val primaryDex = flags.getField("FLAG_FOR_PRIMARY_DEX").getInt(null)
            val background = flags.getField("PRIORITY_BACKGROUND").getInt(null)
            val builderObject = builder.getConstructor(String::class.java, Integer.TYPE)
                .newInstance("install", primaryDex)
            builder.getMethod("setCompilerFilter", String::class.java).invoke(builderObject, "speed")
            builder.getMethod("setPriorityClass", Integer.TYPE).invoke(builderObject, background)
            val parameters = checkNotNull(builder.getMethod("build").invoke(builderObject))
            return DeferredArtAccess(
                finish, id, getPackageName, isApex, isStaged, committed, sessionParams, explicitFilter,
                getManager, pm, art, snapshot, dexoptPackage, finalStatus, successes, parameters,
            )
        }
    }
}
