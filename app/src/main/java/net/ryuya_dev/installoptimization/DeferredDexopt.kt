package net.ryuya_dev.installoptimization

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.CancellationSignal
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal interface DeferredCompiler {
    fun permitsParallel(): Boolean
    fun compile(packageName: String, signal: CancellationSignal): DeferredArtResult
}

internal class DeferredDexopt(
    private val art: DeferredCompiler,
    private val enabled: () -> Boolean,
    private val reportProgress: (String, Boolean) -> Unit = { _, _ -> },
    private val work: GenerationWork = GenerationWork(),
    private val clock: () -> Long = SystemClock::uptimeMillis,
    exclusions: ByteArray = byteArrayOf(),
) {
    // 待機タイマーは次の期限まで眠らせ、実行ワーカーは処理が終わったら解放する。
    private val timer = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "InstallOptimization-timer").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    // ART の処理を 2 件並行で実行中でも、キャンセル用に 1 スレッドを確保する。
    private val worker = ThreadPoolExecutor(3, 3, 20, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }.getOrDefault(Unit)
            task.run()
        }, "InstallOptimization-dexopt").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }
    private val pending = DeferredSessions(exclusions)
    private val waiting = LinkedHashSet<String>()
    private val installWindow = DeferredInstallWindow()
    private var scheduled: ScheduledFuture<*>? = null
    private var scheduleToken = 0L
    private val active = LinkedHashMap<String, CancellationSignal>()
    private var cancellationRequested = false
    private var cpuSample: RegistrationLoad? = null
    private var frozenUntil = 0L

    fun begin(id: Int, packageName: () -> String? = { null }, isHotReloadModule: () -> Boolean) {
        if (!enabled()) return
        // APK の ZIP ディレクトリの読み取り中に他のフックを待たせないよう、ロックの外で調べる。
        val hotReload = runCatching(isHotReloadModule).getOrDefault(true)
        val name = runCatching(packageName).getOrNull()?.takeIf { it.isNotBlank() }
        synchronized(this) {
            val now = clock()
            if (hotReload) {
                pending.exclude(id, now, name)
                // 更新前の APK で待機中だった同一パッケージも除外する。
                if (name != null) waiting.remove(name)
            } else if (name != null) {
                pending.beginOrdinary(id, name)
            }
            if (now < frozenUntil) return
            installWindow.begin(id, now)
            cpuSample = null
            // バックグラウンドのコンパイルは 1 件を残し、並行実行分だけを止める。
            if (active.size > 1 && !cancellationRequested) {
                cancellationRequested = true
                val signal = active.values.last()
                worker.execute {
                    work.run {
                        runCatching { signal.cancel() }.onFailure {
                            Log.w(TAG, "Could not cancel deferred compilation", it)
                        }
                    }
                }
            }
            schedule(now)
        }
    }

    @Synchronized
    fun remember(id: Int): Boolean {
        val now = clock()
        return now >= frozenUntil && pending.remember(id, now)
    }

    fun finish(
        id: Int,
        status: Int,
        candidate: () -> Boolean,
        packageName: () -> String?,
        isHotReloadModule: () -> Boolean,
    ) {
        // 開始時に見えなかったセッションも終了時に再判定する。判定不能時は安全側に倒す。
        val success = status == INSTALL_SUCCEEDED && enabled()
        val excluded = success && runCatching(isHotReloadModule).getOrDefault(true)
        val name = if (success) runCatching(packageName).getOrNull()?.takeIf { it.isNotBlank() } else null
        synchronized(this) {
            val now = clock()
            val skip = excluded || pending.isExcluded(id, name, now)
            if (skip && success) {
                pending.exclude(id, now, name)
                if (name != null) waiting.remove(name)
            }
            val eligible = success && !skip && name != null && now >= frozenUntil
            val needsCompile = pending.finish(id, eligible, eligible && candidate(), now)
            if (needsCompile && name != null) waiting.add(name)
            installWindow.finish(id, now, needsCompile)
            schedule(now)
        }
    }

    private fun schedule(now: Long) {
        scheduled?.cancel(false)
        scheduled = null
        val token = ++scheduleToken
        if (active.isNotEmpty()) return
        if (waiting.isEmpty()) {
            cpuSample = null
            return
        }
        val remaining = installWindow.remaining(now)
        // 既存の待機時間内に初回の負荷を測定する。
        val delay = if (waiting.size > 1 && remaining > CPU_SAMPLE_MS) {
            remaining - CPU_SAMPLE_MS
        } else {
            remaining
        }
        scheduled = timer.schedule({ work.run { runReady(token) } }, delay, TimeUnit.MILLISECONDS)
    }

    private fun runReady(token: Long) {
        val previous = synchronized(this) {
            if (token != scheduleToken) return
            scheduled = null
            cpuSample.takeIf { waiting.size > 1 }
        }
        // ファイルと温度の読み取りはインストール用フックの外で、ロックを保持せずに行う。
        val now = clock()
        val cpu = if (previous != null || installWindowNeedsSample(token, now)) readCpuLoad(now) else null
        val parallel = cpu != null && previous != null &&
            now - previous.timestamp in 100..1_000 &&
            cpu.times[RegistrationLoad.TOTAL]?.let { current ->
                previous.times[RegistrationLoad.TOTAL]?.let { current.isBelow(it, 25) }
            } == true && art.permitsParallel()
        synchronized(this) {
            if (token != scheduleToken) return
            val remaining = installWindow.remaining(now)
            cpuSample = cpu
            if (remaining > 0) {
                scheduled = timer.schedule({ work.run { runReady(token) } }, remaining, TimeUnit.MILLISECONDS)
                return
            }
            if (!enabled()) {
                waiting.clear()
                cpuSample = null
                return
            }
            cancellationRequested = false
            repeat(if (parallel) 2 else 1) {
                val name = waiting.firstOrNull() ?: return
                waiting.remove(name)
                val signal = CancellationSignal()
                active[name] = signal
                worker.execute { work.run { compile(name, signal) } }
            }
        }
    }

    @Synchronized
    private fun installWindowNeedsSample(token: Long, now: Long): Boolean =
        token == scheduleToken && waiting.size > 1 && installWindow.remaining(now) > 0

    private fun readCpuLoad(now: Long): RegistrationLoad? = runCatching {
        File("/proc/stat").useLines { RegistrationLoad.parse(now, it.take(1)) }
    }.getOrNull()

    private fun compile(name: String, signal: CancellationSignal) {
        var retry = false
        try {
            runCatching { reportProgress(name, true) }.onFailure { Log.w(TAG, "開始通知に失敗しました", it) }
            when (art.compile(name, signal)) {
                DeferredArtResult.DONE -> Log.i(TAG, "INSTALL_OPTIMIZATION_DEFERRED_FINISHED")
                DeferredArtResult.NO_CODE -> Unit
                DeferredArtResult.CANCELLED -> retry = true
            }
        } catch (error: Exception) {
            Log.w(TAG, "Deferred compilation failed", error)
        } finally {
            runCatching { reportProgress(name, false) }.onFailure { Log.w(TAG, "終了通知に失敗しました", it) }
            synchronized(this) {
                active.remove(name)
                if (retry && enabled()) waiting.add(name)
                if (active.isEmpty()) schedule(clock())
            }
        }
    }

    @Synchronized
    fun allowReload(): Boolean {
        val now = clock()
        if (active.isNotEmpty() || installWindow.hasActive(now) || pending.hasActive(now)) return false
        if (waiting.isNotEmpty()) {
            if (enabled()) return false
            waiting.clear()
            schedule(now)
        }
        frozenUntil = now + 10_000
        return true
    }

    @Synchronized
    fun savedExclusions(): ByteArray = pending.snapshot(clock())

    /** ホットリロードが後段のゲートで拒否された場合に、リロード用の受付凍結を解除する。 */
    @Synchronized
    fun cancelReloadFreeze() {
        frozenUntil = 0L
    }

    /** ホットリロード受理時や登録ロールバック時に遅延コンパイル用ワーカーを停止する。 */
    fun shutdown() {
        synchronized(this) {
            scheduled?.cancel(false)
            scheduled = null
            scheduleToken++
        }
        timer.shutdownNow()
        worker.shutdownNow()
    }

    private companion object {
        const val INSTALL_SUCCEEDED = 1
        const val CPU_SAMPLE_MS = 250L
    }
}

internal class DeferredInstallWindow(
    private val quietMs: Long = 2_500L,
    private val sessionTimeoutMs: Long = TimeUnit.MINUTES.toMillis(20),
) {
    private val installingUntil = LinkedHashMap<Int, Long>()
    private var quietUntil = 0L

    fun begin(id: Int, now: Long) {
        removeExpired(now)
        if (id > 0 && installingUntil.size < 2048) {
            installingUntil[id] = now + sessionTimeoutMs
        }
    }

    fun finish(id: Int, now: Long, queuedCompilation: Boolean) {
        if (installingUntil.remove(id) != null || queuedCompilation) {
            quietUntil = now + quietMs
        }
    }

    fun hasActive(now: Long): Boolean {
        removeExpired(now)
        return installingUntil.isNotEmpty()
    }

    fun remaining(now: Long): Long {
        removeExpired(now)
        val activeUntil = installingUntil.values.maxOrNull() ?: 0L
        return (maxOf(quietUntil, activeUntil) - now).coerceAtLeast(0L)
    }

    private fun removeExpired(now: Long) {
        installingUntil.entries.removeIf { it.value <= now }
    }
}

internal class DeferredSessions(saved: ByteArray = byteArrayOf()) {
    private data class Finished(val expiry: Long, val excludedPackage: String? = null)
    private val marked = LinkedHashMap<Int, Long>()
    private val finished = LinkedHashMap<Int, Finished>()
    private val excludedPackages = HashMap<String, Int>()
    private val retention = TimeUnit.MINUTES.toMillis(20)

    init {
        if (saved.isNotEmpty()) runCatching {
            DataInputStream(saved.inputStream()).use { input ->
                require(input.readInt() == FORMAT)
                repeat(input.readInt().also { require(it in 0..MAX_FINISHED) }) {
                    val id = input.readInt().also { require(it > 0) }
                    val expiry = input.readLong()
                    val name = input.readUTF().takeIf { it.isNotEmpty() }
                    record(id, Finished(expiry, name))
                }
            }
        }.onFailure {
            finished.clear()
            excludedPackages.clear()
        }
    }

    private fun record(id: Int, entry: Finished) {
        // 期限順に保持し、通常のインストールでは期限切れの先頭部分だけを調べる。
        forget(id)
        finished[id] = entry
        entry.excludedPackage?.let { excludedPackages[it] = id }
        if (finished.size > MAX_FINISHED) forget(finished.keys.first())
    }

    private fun forget(id: Int) {
        finished.remove(id)?.excludedPackage?.let { excludedPackages.remove(it, id) }
    }

    fun beginOrdinary(id: Int, name: String) {
        // 同名の通常 APK に置き換わった場合、旧セッションの重複防止だけを残す。
        val previousId = excludedPackages[name] ?: return
        if (previousId != id) excludedPackages.remove(name)
    }

    fun isExcluded(id: Int, name: String?, now: Long): Boolean =
        finished[id]?.let { it.expiry > now && it.excludedPackage != null } == true ||
            (name != null && excludedPackages[name]?.let { finished[it]?.expiry }?.let { it > now } == true)

    fun remember(id: Int, now: Long): Boolean {
        hasActive(now)
        if (id <= 0 || id in finished || (id !in marked && marked.size >= 2048)) return false
        marked[id] = now
        return true
    }

    fun exclude(id: Int, now: Long, packageName: String? = null) {
        if (id <= 0) return
        marked.remove(id)
        record(id, Finished(now + retention, packageName))
    }

    fun finish(id: Int, succeeded: Boolean, allowUntracked: Boolean = false, now: Long): Boolean {
        hasActive(now)
        val tracked = marked.remove(id) != null
        if (id <= 0 || (!tracked && !allowUntracked) || id in finished) return false
        exclude(id, now)
        return succeeded
    }

    fun hasActive(now: Long): Boolean {
        marked.entries.removeIf { now - it.value >= retention }
        while (finished.isNotEmpty()) {
            val oldest = finished.entries.first()
            if (oldest.value.expiry > now) break
            forget(oldest.key)
        }
        return marked.isNotEmpty()
    }

    /** 旧世代の型を参照しないよう、ID・有効期限・除外パッケージ名をバイト列にする。 */
    fun snapshot(now: Long): ByteArray {
        hasActive(now)
        if (finished.isEmpty()) return byteArrayOf()
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeInt(FORMAT)
            output.writeInt(finished.size)
            for ((id, entry) in finished) {
                output.writeInt(id)
                output.writeLong(entry.expiry)
                output.writeUTF(entry.excludedPackage?.takeIf { excludedPackages[it] == id }.orEmpty())
            }
        }
        return bytes.toByteArray()
    }

    private companion object {
        const val FORMAT = 1
        const val MAX_FINISHED = 4096
    }
}

internal enum class DeferredArtResult { DONE, NO_CODE, CANCELLED }

private class PackageCodeAccess(snapshotClass: Class<*>, loader: ClassLoader) {
    private val getState = snapshotClass.getMethod("getPackageState", String::class.java)
    private val getPackage = getState.returnType.getMethod("getAndroidPackage")
    private val getSplits = getPackage.returnType.getMethod("getSplits")
    private val hasCode = loader.loadClass("com.android.server.pm.pkg.AndroidPackageSplit").getMethod("isHasCode")

    fun isResourceOnly(snapshot: Any, name: String): Boolean = runCatching {
        val state = getState.invoke(snapshot, name) ?: return false
        val pkg = getPackage.invoke(state) ?: return false
        val splits = getSplits.invoke(pkg) as List<*>
        splits.isNotEmpty() && splits.all { hasCode.invoke(it) == false }
    }.getOrDefault(false)
}

@SuppressLint("PrivateApi")
private class DeferredDeviceState(loader: ClassLoader) {
    private val property = loader.loadClass("android.os.SystemProperties").getMethod("get", String::class.java)
    private val service = loader.loadClass("android.os.ServiceManager").getMethod("getService", String::class.java)
    private val thermal = loader.loadClass("android.os.IThermalService")
    private val asInterface = loader.loadClass("android.os.IThermalService" + '$' + "Stub")
        .getMethod("asInterface", IBinder::class.java)
    private val thermalStatus = thermal.getMethod("getCurrentThermalStatus")

    fun permitsParallel(): Boolean = runCatching {
        val count = Runtime.getRuntime().availableProcessors()
        val cpuSet = property.invoke(null, "dalvik.vm.background-dex2oat-cpu-set") as String
        val cores = if (cpuSet.isBlank()) count else cpuSet.split(',').distinct().count { it.toIntOrNull() != null }
        if (minOf(count, cores) < 6 || property.invoke(null, "dev.ssrm.app.install.standby") != "-1") return false
        val binder = service.invoke(null, "thermalservice") ?: return false
        val manager = asInterface.invoke(null, binder) ?: return false
        thermalStatus.invoke(manager) == PowerManager.THERMAL_STATUS_NONE
    }.getOrDefault(false)
}

internal class DeferredArtAccess private constructor(
    val finish: Method,
    val validated: Method,
    private val id: Field,
    private val getPackageName: Method,
    private val isApex: Method,
    private val isStaged: Method,
    private val committed: Field,
    private val sessionParams: Field,
    private val resolvedBaseFile: Field?,
    private val explicitFilter: Field?,
    private val getManager: Method,
    private val pmClass: Class<*>,
    private val artClass: Class<*>,
    private val snapshot: Method,
    private val dexoptPackage: Method,
    private val finalStatus: Method,
    private val successfulDexoptStatuses: Set<Int>,
    private val cancelledDexoptStatus: Int?,
    private val params: Any,
    private val code: PackageCodeAccess?,
    private val device: DeferredDeviceState?,
) : DeferredCompiler {
    fun sessionId(session: Any): Int = id.getInt(session)
    fun packageName(session: Any): String? = getPackageName.invoke(session) as String?

    fun usesHotReload(session: Any): Boolean =
        packageName(session) == BuildConfig.APPLICATION_ID ||
            (resolvedBaseFile?.get(session) as? File)?.let(HotReloadModule::matches) == true

    fun isCommitted(session: Any): Boolean = (committed.get(session) as AtomicBoolean).get()

    fun isOrdinarySession(session: Any): Boolean =
        isApex.invoke(session) == false && isStaged.invoke(session) == false

    fun isDeferredCandidate(session: Any): Boolean = runCatching {
        val filter = explicitFilter ?: return false
        isCommitted(session) && isOrdinarySession(session) &&
            packageName(session) != BuildConfig.APPLICATION_ID &&
            filter.get(sessionParams.get(session)) == null
    }.getOrDefault(false)

    override fun permitsParallel(): Boolean = cancelledDexoptStatus != null && device?.permitsParallel() == true

    override fun compile(packageName: String, signal: CancellationSignal): DeferredArtResult {
        if (signal.isCanceled) return DeferredArtResult.CANCELLED
        val pm = checkNotNull(getManager.invoke(null, pmClass))
        return (snapshot.invoke(pm) as AutoCloseable).use { fresh ->
            if (code?.isResourceOnly(fresh, packageName) == true) return DeferredArtResult.NO_CODE
            val art = checkNotNull(getManager.invoke(null, artClass))
            val result = checkNotNull(if (cancelledDexoptStatus == null) {
                dexoptPackage.invoke(art, fresh, packageName, params)
            } else {
                dexoptPackage.invoke(art, fresh, packageName, params, signal)
            })
            val status = finalStatus.invoke(result) as Int
            if (status == cancelledDexoptStatus && signal.isCanceled) return DeferredArtResult.CANCELLED
            check(status in successfulDexoptStatuses) { "ART status $status" }
            DeferredArtResult.DONE
        }
    }

    companion object {
        @SuppressLint("PrivateApi")
        fun resolve(loader: ClassLoader): DeferredArtAccess {
            val regDex = InstallDexResolvers.resolveRegistration()
            val artDex = InstallDexResolvers.resolveArtManager()
            val session = loader.loadClass(regDex?.sessionClass ?: "com.android.server.pm.PackageInstallerSession")
            val id = session.getDeclaredField("sessionId").apply { isAccessible = true }
            check(id.type == Integer.TYPE)
            val finish = session.getDeclaredMethod("dispatchSessionFinished", Integer.TYPE, String::class.java, Bundle::class.java)
            check(finish.returnType == Void.TYPE)
            val validated = session.getDeclaredMethod("streamValidateAndCommit")
            check(validated.returnType == Boolean::class.javaPrimitiveType)
            val getPackageName = session.getMethod("getPackageName")
            check(getPackageName.returnType == String::class.java)
            val isApex = session.getMethod("isApexSession")
            val isStaged = session.getMethod("isStaged")
            val committed = session.getDeclaredField("mCommitted").apply { isAccessible = true }
            check(committed.type == AtomicBoolean::class.java)
            val sessionParams = session.getDeclaredField("params").apply { isAccessible = true }
            val resolvedBaseFile = runCatching {
                session.getDeclaredField("mResolvedBaseFile").apply { isAccessible = true }
                    .takeIf { it.type == File::class.java }
            }.getOrNull()
            val explicitFilter = runCatching {
                sessionParams.type.getDeclaredField("dexoptCompilerFilter").apply { isAccessible = true }
                    .takeIf { it.type == String::class.java }
            }.getOrNull()
            val registry = loader.loadClass("com.android.server.LocalManagerRegistry")
            val getManager = registry.getMethod("getManager", Class::class.java)
            val pm = loader.loadClass("com.android.server.pm.PackageManagerLocal")
            val snapshot = pm.getMethod("withFilteredSnapshot")
            check(AutoCloseable::class.java.isAssignableFrom(snapshot.returnType))
            val art = loader.loadClass(artDex?.artClass ?: "com.android.server.art.ArtManagerLocal")
            val paramsName = artDex?.dexoptParamsClass ?: "com.android.server.art.model.DexoptParams"
            val params = loader.loadClass(paramsName)
            val builder = loader.loadClass("$paramsName\$Builder")
            val direct = art.getMethod("dexoptPackage", snapshot.returnType, String::class.java, params)
            val result = direct.returnType
            val cancellable = runCatching {
                val method = art.getMethod("dexoptPackage", snapshot.returnType, String::class.java, params, CancellationSignal::class.java)
                method to result.getField("DEXOPT_CANCELLED").getInt(null)
            }.getOrNull()
            val finalStatus = result.getMethod("getFinalStatus")
            val successes = setOf(result.getField("DEXOPT_SKIPPED").getInt(null), result.getField("DEXOPT_PERFORMED").getInt(null))
            val flags = loader.loadClass(artDex?.artFlagsClass ?: "com.android.server.art.model.ArtFlags")
            val primaryDex = flags.getField("FLAG_FOR_PRIMARY_DEX").getInt(null)
            val background = flags.getField("PRIORITY_BACKGROUND").getInt(null)
            val builderObject = builder.getConstructor(String::class.java, Integer.TYPE)
                .newInstance("install", primaryDex)
            builder.getMethod("setCompilerFilter", String::class.java).invoke(builderObject, "speed")
            builder.getMethod("setPriorityClass", Integer.TYPE).invoke(builderObject, background)
            val parameters = checkNotNull(builder.getMethod("build").invoke(builderObject))
            return DeferredArtAccess(
                finish, validated, id, getPackageName, isApex, isStaged, committed, sessionParams, resolvedBaseFile, explicitFilter,
                getManager, pm, art, snapshot, cancellable?.first ?: direct, finalStatus, successes,
                cancellable?.second, parameters,
                runCatching { PackageCodeAccess(snapshot.returnType, loader) }.getOrNull(),
                runCatching { DeferredDeviceState(loader) }.getOrNull(),
            )
        }
    }
}
