package net.ryuya_dev.installoptimization

import dev.ryuya.xposedkit.CrashGuardState
import dev.ryuya.xposedkit.CrashGuardStorage
import dev.ryuya.xposedkit.HotReloadGate
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HotReloadLifecycleTest {
    @get:Rule val temp = TemporaryFolder()

    private val loader = object : ClassLoader() {}
    private var hostLoader: ClassLoader? = loader
    private var savedLoader: ClassLoader? = null
    private var deferredAllowed = true
    private val events = mutableListOf<String>()
    private val healthy = CountDownLatch(1)
    private val gate = HotReloadGate()
    private val work = GenerationWork(gate)
    private val coordinator = HotReloadCoordinator(
        work = work,
        reloadGate = gate,
        hostLoaderProvider = { hostLoader },
        allowDeferredReload = {
            events += "allow"
            deferredAllowed
        },
        cancelDeferredReloadFreeze = { events += "unfreeze" },
    )
    private lateinit var guard: SystemServerCrashGuard
    private lateinit var stateFile: File
    private lateinit var cacheWorker: ThreadPoolExecutor

    @Before
    fun setUp() {
        DexFeatureCache.resetForTest()
        DexFeatureCache.cacheFile = File(temp.root, "cache.properties")
        DexFeatureCache.fingerprintProvider = { "fp-1" }
        DexFeatureCache.providerInvoker = { null }
        DexFeatureCache.resolve("feature", temp.newFile("services.jar").path)
        cacheWorker = checkNotNull(DexFeatureCache.currentBackgroundExecutorForTest())

        gate.track()
        gate.addRetireAction { events += "unhook" }
        gate.addRetireAction { events += "deferred" }
        gate.addRetireAction {
            DexFeatureCache.shutdown()
            events += "cache"
        }
        gate.addRetireAction {
            guard.shutdown()
            events += "guard"
        }
    }

    @After
    fun tearDown() {
        if (::guard.isInitialized) guard.shutdown()
        DexFeatureCache.resetForTest()
    }

    private fun scheduleHealthy(delayMs: Long = 250L) {
        stateFile = File(temp.root, "dexpilot_crash_guard.properties")
        guard = SystemServerCrashGuard(
            stateFile = stateFile,
            fingerprintProvider = { "fp-1" },
            healthyDelayMs = delayMs,
            logWarn = { _, _ -> },
            logInfo = { if (it.startsWith("CRASH_GUARD_HEALTHY")) healthy.countDown() },
        )
        assertTrue(guard.beginAttempt(resetEpoch = 0L).state.pending)
        guard.scheduleHealthy()
    }

    private fun prepareHotReload(): Boolean = coordinator.prepareHotReload { value ->
        events += "save"
        savedLoader = value
    }

    private fun assertOldGenerationHealthy() {
        assertNull(savedLoader)
        assertFalse(gate.isRetired)
        assertTrue(gate.runOrBypass({ false }) { true })
        assertSame(cacheWorker, DexFeatureCache.currentBackgroundExecutorForTest())
        assertFalse(cacheWorker.isShutdown)
        assertTrue(healthy.await(3, TimeUnit.SECONDS))
        assertEquals(
            CrashGuardState(moduleVersion = BuildConfig.VERSION_CODE, scopeSignature = "fp-1"),
            CrashGuardStorage.read(stateFile, signatureKey = "fingerprint"),
        )
    }

    @Test
    fun missingLoaderLeavesTimerRunningWithoutFreezing() {
        hostLoader = null
        scheduleHealthy()
        assertFalse(prepareHotReload())
        assertTrue(events.isEmpty())
        assertOldGenerationHealthy()
    }

    @Test
    fun busyDeferredQueueKeepsTimerAndCacheRunning() {
        deferredAllowed = false
        scheduleHealthy()
        assertFalse(prepareHotReload())
        assertEquals(listOf("allow"), events)
        assertOldGenerationHealthy()
    }

    @Test
    fun runningHookRefusesReloadBeforeFreezingQueue() {
        val reloader = Executors.newSingleThreadExecutor()
        try {
            val retired = gate.runOrBypass({ error("フックが既に停止しています") }) {
                reloader.submit<Boolean> {
                    scheduleHealthy()
                    prepareHotReload()
                }.get(3, TimeUnit.SECONDS)
            }
            assertFalse(retired)
            assertTrue(events.isEmpty())
            assertOldGenerationHealthy()
        } finally {
            reloader.shutdownNow()
        }
    }

    @Test
    fun failedSaveUnfreezesQueueWithoutRetiring() {
        scheduleHealthy()
        assertThrows(IllegalStateException::class.java) {
            coordinator.prepareHotReload { error("保存失敗") }
        }
        assertEquals(listOf("allow", "unfreeze"), events)
        assertOldGenerationHealthy()
    }

    @Test
    fun acceptedReloadSavesLoaderStopsWorkersAndBypassesOldHooks() {
        scheduleHealthy(delayMs = 50_000L)
        val scheduler = checkNotNull(guard.currentSchedulerForTest())
        assertTrue(prepareHotReload())
        assertSame(loader, savedLoader)
        assertTrue(gate.isRetired)
        assertEquals(listOf("allow", "save", "guard", "cache", "deferred", "unhook"), events)
        assertTrue(scheduler.awaitTermination(3, TimeUnit.SECONDS))
        assertTrue(cacheWorker.awaitTermination(3, TimeUnit.SECONDS))
        assertNull(guard.currentSchedulerForTest())
        assertNull(DexFeatureCache.currentBackgroundExecutorForTest())
        assertEquals(1L, healthy.count)
        assertEquals(1, CrashGuardStorage.read(stateFile, signatureKey = "fingerprint").strikes)
        assertTrue(gate.runOrBypass({ true }) { false })
    }

    @Test
    fun runningIpcBlocksRetirementEvenAfterFutureIsCancelled() {
        scheduleHealthy(50_000L)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val ipc = checkNotNull(DexFeatureCache.ipcExecutorOrNull())
        val future = ipc.submit {
            work.run {
                started.countDown()
                // 割り込みだけでは終了しない Binder 呼び出しを再現する。
                while (true) {
                    try {
                        release.await(3, TimeUnit.SECONDS)
                        break
                    } catch (_: InterruptedException) {
                        continue
                    }
                }
            }
            returned.countDown()
        }
        try {
            assertTrue(started.await(3, TimeUnit.SECONDS))
            future.cancel(true)
            assertTrue(work.busy)
            assertFalse(prepareHotReload())
            assertFalse(gate.isRetired)
        } finally {
            release.countDown()
        }
        assertTrue(returned.await(3, TimeUnit.SECONDS))
        assertFalse(work.busy)
        assertTrue(prepareHotReload())
        assertNull(work.run { true })
    }
}
