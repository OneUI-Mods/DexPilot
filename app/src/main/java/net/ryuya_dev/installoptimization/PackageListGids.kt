package net.ryuya_dev.installoptimization

import android.os.Handler
import android.util.ArrayMap
import android.util.SparseArray
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicReference

internal class GidSnapshotMemo(private val readState: () -> Any?) {
    private var state: Any? = null
    private val values = HashMap<Int, IntArray>()
    var hits = 0
        private set

    fun get(uid: Int, calculate: () -> Any?): Any? {
        val current = readState()
        if (state !== current) {
            state = current
            values.clear()
        }
        if (current == null) return calculate()
        values[uid]?.let {
            hits++
            return it.copyOf()
        }

        val result = calculate()
        if (result is IntArray && readState() === current) {
            values[uid] = result.copyOf()
        }
        return result
    }
}

internal data class PermissionGidDefinition(val gids: List<Int>, val perUser: Boolean)

internal class GidSaveResults(
    val definitions: Map<String, PermissionGidDefinition>,
    val globalGids: IntArray,
    private var previous: GidSaveResults? = null,
    private val limit: Int = 8192,
) {
    private class Entry(val flags: Any?, val value: IntArray)

    private val results = HashMap<Int, Entry>()
    var reused = 0
        private set
    var fromPreviousSave = 0
        private set

    init {
        if (previous?.definitions != definitions || previous?.globalGids?.contentEquals(globalGids) != true) {
            previous = null
        }
    }

    // 不変の AccessState が入れ替わるたびに Scope がキャッシュを更新する。
    fun getInCurrentGeneration(uid: Int): IntArray? = results[uid]?.let {
        reused++
        it.value.copyOf()
    }

    fun get(uid: Int, flags: Any?): IntArray? {
        results[uid]?.takeIf { it.flags === flags }?.let {
            reused++
            return it.value.copyOf()
        }
        val found = previous?.results?.get(uid)?.takeIf { it.flags === flags } ?: return null
        if (results.size < limit) results[uid] = found
        reused++
        fromPreviousSave++
        return found.value.copyOf()
    }

    fun record(uid: Int, flags: Any?, result: IntArray) {
        if (results.size < limit) results[uid] = Entry(flags, result.copyOf())
    }

    fun finish(): GidSaveResults = apply { previous = null }
}

internal class PackageListGids private constructor(
    val writeList: Method,
    val getGids: Method,
    private val outer: Field,
    private val implementation: Field,
    private val accessService: Field,
    private val state: Field,
    private val incremental: IncrementalAccess?,
) {
    private class PreviousSave(val provider: Any, val results: GidSaveResults)
    @Volatile private var lastSave: PreviousSave? = null

    fun clearHistory() {
        lastSave = null
    }

    fun shutdown() {
        incremental?.shutdown()
        clearHistory()
    }

    inner class Warmup(
        val validated: Method,
        private val pm: Field,
        private val provider: Field,
        private val handler: Field,
    ) {
        fun prepare(session: Any, work: GenerationWork): Boolean {
            val cache = incremental ?: return false
            val manager = pm.get(session)
            val receiver = provider.get(manager) ?: return false
            val service = serviceFor(receiver) ?: return false
            val checker = accessService.get(service) ?: return false
            val current = state.get(checker) ?: return false
            return cache.prepare(current, handler.get(manager) as Handler, work)
        }
    }

    fun resolveWarmup(loader: ClassLoader): Warmup? {
        if (incremental == null) return null
        return runCatching {
            val session = loader.loadClass("com.android.server.pm.PackageInstallerSession")
            val validated = session.getDeclaredMethod("streamValidateAndCommit")
            val pm = session.getDeclaredField("mPm").apply { isAccessible = true }
            val provider = pm.type.getDeclaredField("mPermissionManager").apply { isAccessible = true }
            val handler = pm.type.getDeclaredField("mBackgroundHandler").apply { isAccessible = true }
            check(validated.returnType == Boolean::class.javaPrimitiveType)
            check(outer.declaringClass.isAssignableFrom(provider.type))
            check(Handler::class.java.isAssignableFrom(handler.type))
            Warmup(validated, pm, provider, handler)
        }.getOrNull()
    }

    private fun serviceFor(receiver: Any): Any? {
        val owner = outer.get(receiver) ?: return null
        return implementation.get(owner)?.takeIf(accessService.declaringClass::isInstance)
    }

    inner class Scope(reusePrevious: Boolean = true) {
        private val inputs = incremental?.takeIf { reusePrevious && Thread.currentThread().name == "PackageManager" }
        private var provider: Any? = null
        private var permissionService: Any? = null
        private var checker: Any? = null
        private var fallback: GidSnapshotMemo? = null
        private var generation: Any? = null
        private var view: IncrementalAccess.View? = null
        private var results: GidSaveResults? = null
        val hits get() = (results?.reused ?: 0) + (fallback?.hits ?: 0)
        val previousHits get() = results?.fromPreviousSave ?: 0

        fun get(receiver: Any, uid: Int, calculate: () -> Any?): Any? {
            if (provider !== receiver) {
                provider = receiver
                connect(receiver)
                generation = null
                view = null
                results = null
            }

            val service = permissionService
            val access = inputs
            if (service != null && access != null && uid >= 0) {
                val current = readState()
                if (generation !== current) {
                    generation = current
                    view = current?.let { runCatching { access.open(it, service) }.getOrNull() }
                    val previous = lastSave?.takeIf { it.provider === receiver }?.results
                    results = view?.let { GidSaveResults(it.definitions, it.gids, previous) }
                }
                val snapshot = view
                val memo = results
                if (snapshot != null && memo != null) {
                    memo.getInCurrentGeneration(uid)?.let { return it }
                    val flags = runCatching { snapshot.flags(uid) }
                    if (flags.isSuccess) {
                        val key = flags.getOrNull()
                        memo.get(uid, key)?.let { return it }
                        val original = calculate()
                        if (original is IntArray && readState() === current) memo.record(uid, key, original)
                        return original
                    }
                }
            }

            val memo = fallback ?: return calculate()
            return memo.get(uid, calculate)
        }

        fun publish() {
            val owner = provider ?: return
            val completed = results ?: return
            lastSave = PreviousSave(owner, completed.finish())
        }

        private fun connect(receiver: Any) {
            permissionService = runCatching { serviceFor(receiver) }.getOrNull()
            checker = runCatching { permissionService?.let(accessService::get) }.getOrNull()
            fallback = checker?.let { GidSnapshotMemo(::readState) }
        }

        private fun readState(): Any? = runCatching { checker?.let(state::get) }.getOrNull()
    }

    private class IncrementalAccess private constructor(
        private val users: Method,
        private val system: Method,
        private val permissions: Method,
        private val permissionMap: Field,
        private val permissionGids: Field,
        private val perUser: Field,
        private val uidFlags: Method,
        private val array: Field,
        private val immutable: Field,
        private val systemConfig: Field,
        private val globalGids: Field,
    ) {
        inner class View(
            val definitions: Map<String, PermissionGidDefinition>,
            val gids: IntArray,
            private val allUsers: SparseArray<*>,
        ) {
            private val users = SparseArray<SparseArray<*>?>()

            fun flags(uid: Int): Any? {
                val user = uid / PER_USER_RANGE
                if (users.indexOfKey(user) < 0) {
                    val state = allUsers[user]?.let(immutable::get)
                    users.put(user, state?.let(uidFlags::invoke)?.let { array.get(it) as SparseArray<*> })
                }
                return users[user]?.get(uid % PER_USER_RANGE)?.let(immutable::get)
            }
        }

        private class PermissionDefinitions(
            val source: WeakReference<ArrayMap<*, *>>,
            val data: Map<String, PermissionGidDefinition>,
        )

        private val lastDefinitions = AtomicReference<PermissionDefinitions?>()
        private var queued: Pair<Handler, Runnable>? = null
        private var stopped = false

        // 新しい AccessState で権限を変更するときは先に内部マップが複製される。
        private fun permissionMapOf(state: Any): ArrayMap<*, *> =
            permissionMap.get(permissions.invoke(system.invoke(state))) as ArrayMap<*, *>

        @Synchronized
        fun prepare(state: Any, handler: Handler, work: GenerationWork): Boolean {
            if (stopped || queued != null) return false
            val permissions = permissionMapOf(state)
            val previous = lastDefinitions.get()
            if (previous?.source?.get() === permissions) return false
            val task = Runnable {
                work.run {
                    try {
                        if (lastDefinitions.get() === previous) {
                            val results = runCatching { buildDefinitions(permissions) }.getOrNull() ?: return@run
                            lastDefinitions.compareAndSet(previous, PermissionDefinitions(WeakReference(permissions), results))
                        }
                    } finally {
                        synchronized(this) { queued = null }
                    }
                }
            }
            queued = handler to task
            val posted = runCatching { handler.post(task) }.getOrDefault(false)
            if (!posted) queued = null
            return posted
        }

        @Synchronized
        fun shutdown() {
            stopped = true
            queued?.let { (handler, task) -> handler.removeCallbacks(task) }
            queued = null
            lastDefinitions.set(null)
        }

        private fun definitionsFor(allPermissions: ArrayMap<*, *>): Map<String, PermissionGidDefinition> {
            val previous = lastDefinitions.get()
            if (previous?.source?.get() === allPermissions) return previous.data
            val definitions = buildDefinitions(allPermissions)
            lastDefinitions.set(PermissionDefinitions(WeakReference(allPermissions), definitions))
            return definitions
        }

        private fun buildDefinitions(allPermissions: ArrayMap<*, *>): Map<String, PermissionGidDefinition> =
            buildMap {
                for (index in 0 until allPermissions.size) {
                    val permission = allPermissions.valueAt(index)
                    val groups = permissionGids.get(permission) as IntArray
                    if (groups.isNotEmpty()) {
                        val name = allPermissions.keyAt(index) as String
                        put(name, PermissionGidDefinition(groups.toList(), perUser.getBoolean(permission)))
                    }
                }
            }
        fun open(state: Any, service: Any): View {
            val allPermissions = permissionMapOf(state)
            val gids = globalGids.get(systemConfig.get(service)) as IntArray
            return View(definitionsFor(allPermissions), gids.copyOf(), array.get(users.invoke(state)) as SparseArray<*>)
        }

        companion object {
            private const val PER_USER_RANGE = 100_000

            fun resolve(loader: ClassLoader, permission: Class<*>, accessState: Class<*>): IncrementalAccess {
                // 保存をまたぐ再利用は確認済みのコピーオンライト構造に限定する。
                check(InstallerFramework.supports(InstallerFramework.Feature.GID_HISTORY))
                val users = accessState.getDeclaredMethod("getUserStates")
                val system = accessState.getDeclaredMethod("getSystemState")
                val permissions = system.returnType.getDeclaredMethod("getPermissions")
                val map = permissions.returnType.getDeclaredField("map").apply { isAccessible = true }
                check(ArrayMap::class.java.isAssignableFrom(map.type))
                val declaration = loader.loadClass("com.android.server.permission.access.permission.Permission")
                val gids = declaration.getDeclaredField("gids").apply { isAccessible = true }
                val perUser = declaration.getDeclaredField("areGidsPerUser").apply { isAccessible = true }
                check(gids.type == IntArray::class.java && perUser.type == Boolean::class.javaPrimitiveType)
                val userState = loader.loadClass("com.android.server.permission.access.MutableUserState")
                val uidFlags = userState.getDeclaredMethod("getAppIdPermissionFlags")
                check(users.returnType == uidFlags.returnType)
                val array = users.returnType.getDeclaredField("array").apply { isAccessible = true }
                check(SparseArray::class.java.isAssignableFrom(array.type))
                val reference = loader.loadClass("com.android.server.permission.access.immutable.MutableReference")
                val immutable = reference.getDeclaredField("immutable").apply { isAccessible = true }
                val systemConfig = permission.getDeclaredField("systemConfig").apply { isAccessible = true }
                val globalGids = systemConfig.type.getDeclaredField("mGlobalGids").apply { isAccessible = true }
                check(globalGids.type == IntArray::class.java)
                return IncrementalAccess(
                    users, system, permissions, map, gids, perUser, uidFlags, array, immutable, systemConfig, globalGids,
                )
            }
        }
    }

    companion object {
        fun resolve(loader: ClassLoader): PackageListGids {
            val dex = InstallDexResolvers.resolvePackageListGids()
            val settings = loader.loadClass(dex?.settingsClass ?: "com.android.server.pm.Settings")
            val service = loader.loadClass(dex?.permissionManagerClass ?: "com.android.server.pm.permission.PermissionManagerService")
            val internal = loader.loadClass(dex?.permissionInternalClass ?: (service.name + "\$PermissionManagerServiceInternalImpl"))
            val permission = loader.loadClass(dex?.permissionServiceClass ?: "com.android.server.permission.access.permission.PermissionService")
            val checker = loader.loadClass(dex?.accessCheckingClass ?: "com.android.server.permission.access.AccessCheckingService")
            val writeList = settings.getDeclaredMethod("writePackageListLPrInternal", Int::class.javaPrimitiveType)
            val gids = internal.getDeclaredMethod("getGidsForUid", Int::class.javaPrimitiveType)
            val outer = internal.getDeclaredField("this\$0").apply { isAccessible = true }
            val implementation = service.getDeclaredField("mPermissionManagerServiceImpl").apply { isAccessible = true }
            val accessService = permission.getDeclaredField("service").apply { isAccessible = true }
            val state = checker.getDeclaredField("state").apply { isAccessible = true }
            check(writeList.returnType == Void.TYPE && gids.returnType == IntArray::class.java)
            check(outer.type == service && accessService.type == checker && Modifier.isVolatile(state.modifiers))
            check(state.type.name == "com.android.server.permission.access.AccessState")
            val history = runCatching { IncrementalAccess.resolve(loader, permission, state.type) }.getOrNull()
            return PackageListGids(writeList, gids, outer, implementation, accessService, state, history)
        }
    }
}
