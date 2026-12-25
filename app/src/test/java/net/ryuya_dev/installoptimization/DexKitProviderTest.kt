package net.ryuya_dev.installoptimization

import android.os.Process
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** DexKitProvider の認可・排他同期・負キャッシュ対称性・UI 非ブロック起動を検証するユニットテスト。 */
class DexKitProviderTest {
    @get:Rule val temp = TemporaryFolder()

    @Before
    fun setUp() {
        DexFeatureCache.resetForTest()
        DexFeatureCache.fingerprintProvider = { "fp-test" }
    }

    @After
    fun tearDown() {
        DexFeatureCache.resetForTest()
    }

    @Test
    fun rejectsUnauthorizedCallerUidWithSecurityException() {
        val myUid = 10310
        assertTrue(DexKitProvider.isAuthorizedCallerUid(Process.SYSTEM_UID, myUid))
        assertTrue(DexKitProvider.isAuthorizedCallerUid(myUid, myUid))
        assertFalse(DexKitProvider.isAuthorizedCallerUid(2000, myUid))
        assertFalse(DexKitProvider.isAuthorizedCallerUid(10999, myUid))

        DexKitProvider.enforceCallerAuthorized(Process.SYSTEM_UID, myUid, logDenied = {})
        DexKitProvider.enforceCallerAuthorized(myUid, myUid, logDenied = {})

        var logged = false
        val error =
            runCatching {
                DexKitProvider.enforceCallerAuthorized(10888, myUid, logDenied = { logged = true })
            }.exceptionOrNull()
        assertTrue(error is SecurityException)
        assertTrue(logged)
    }

    @Test
    fun transientErrorsDoNotPersistMissingStateAndCommitIsUsedForPersistence() {
        val jar = temp.newFile("services.jar").apply { writeText("jar") }
        val prefs = InMemorySharedPreferences()
        val remote = InMemorySharedPreferences()
        val feature = InstallDexResolvers.FEATURE_THERMAL_STANDBY
        val key = DexFeatureCache.buildKey(feature, jar)

        // resolveWithStore: 一時例外では STATE_MISSING を保存しない
        val failed =
            DexKitProvider.resolveWithStore(
                feature = feature,
                jar = jar,
                prefs = prefs,
                remotePrefsProvider = { remote },
                scanner = { DexKitProvider.ScanOutcome.Failed(UnsatisfiedLinkError("dexkit")) },
                logInfo = {},
                logWarn = {},
            )
        assertTrue(failed is DexKitProvider.ScanOutcome.Failed)
        assertNull(prefs.getString(key, null))

        // warmupWithStore: 一時例外では STATE_MISSING を保存しない
        DexKitProvider.warmupWithStore(
            features = listOf(feature),
            jar = jar,
            prefs = prefs,
            remotePrefsProvider = { remote },
            batchScanner = { mapOf(feature to DexKitProvider.ScanOutcome.Failed(RuntimeException("io"))) },
            logInfo = {},
            logWarn = {},
        )
        assertNull(prefs.getString(key, null))

        // resolveWithStore / warmupWithStore ともに正常未一致のみ commit() で対称保存する
        val missing =
            DexKitProvider.resolveWithStore(
                feature = feature,
                jar = jar,
                prefs = prefs,
                remotePrefsProvider = { remote },
                scanner = { DexKitProvider.ScanOutcome.Missing },
                logInfo = {},
                logWarn = {},
            )
        assertEquals(DexKitProvider.ScanOutcome.Missing, missing)
        val raw1 = prefs.getString(key, null)
        assertNotNull(raw1)
        assertFalse(DexFeatureCache.decode(raw1!!)!!.ready)
        assertEquals(1, prefs.commitCount.get())
        assertEquals(0, prefs.applyCount.get())
        assertEquals(1, remote.commitCount.get())
        assertEquals(0, remote.applyCount.get())

        val prefs2 = InMemorySharedPreferences()
        val remote2 = InMemorySharedPreferences()
        DexKitProvider.warmupWithStore(
            features = listOf(feature),
            jar = jar,
            prefs = prefs2,
            remotePrefsProvider = { remote2 },
            batchScanner = { mapOf(feature to DexKitProvider.ScanOutcome.Missing) },
            logInfo = {},
            logWarn = {},
        )
        assertEquals(raw1, prefs2.getString(key, null))
        assertEquals(1, prefs2.commitCount.get())
        assertEquals(0, prefs2.applyCount.get())
    }

    @Test
    fun warmupAndResolveAreMutuallyExclusiveUnderSharedLock() {
        val jar = temp.newFile("services.jar").apply { writeText("jar") }
        val prefs = InMemorySharedPreferences()
        val remote = InMemorySharedPreferences()
        val feature = InstallDexResolvers.FEATURE_INSTALL_DEXOPT
        val warmupStarted = CountDownLatch(1)
        val releaseWarmup = CountDownLatch(1)
        val activeScanners = AtomicInteger(0)
        val peakScanners = AtomicInteger(0)
        val resolveScans = AtomicInteger(0)

        val pool = Executors.newFixedThreadPool(2)
        try {
            val warmupFuture =
                pool.submit {
                    DexKitProvider.warmupWithStore(
                        features = listOf(feature),
                        jar = jar,
                        prefs = prefs,
                        remotePrefsProvider = { remote },
                        batchScanner = { features ->
                            val now = activeScanners.incrementAndGet()
                            peakScanners.accumulateAndGet(now, ::maxOf)
                            warmupStarted.countDown()
                            releaseWarmup.await(3, TimeUnit.SECONDS)
                            activeScanners.decrementAndGet()
                            features.associateWith {
                                DexKitProvider.ScanOutcome.Ready(
                                    mapOf("helper" to "com.example.Helper", "request" to "com.example.Req"),
                                )
                            }
                        },
                        logInfo = {},
                        logWarn = {},
                    )
                }

            assertTrue(warmupStarted.await(2, TimeUnit.SECONDS))

            val resolveFuture =
                pool.submit<DexKitProvider.ScanOutcome> {
                    DexKitProvider.resolveWithStore(
                        feature = feature,
                        jar = jar,
                        prefs = prefs,
                        remotePrefsProvider = { remote },
                        scanner = {
                            val now = activeScanners.incrementAndGet()
                            peakScanners.accumulateAndGet(now, ::maxOf)
                            resolveScans.incrementAndGet()
                            activeScanners.decrementAndGet()
                            DexKitProvider.ScanOutcome.Missing
                        },
                        logInfo = {},
                        logWarn = {},
                    )
                }

            Thread.sleep(50L)
            releaseWarmup.countDown()

            warmupFuture.get(3, TimeUnit.SECONDS)
            val outcome = resolveFuture.get(3, TimeUnit.SECONDS)

            assertEquals(1, peakScanners.get())
            assertEquals(0, resolveScans.get())
            assertTrue(outcome is DexKitProvider.ScanOutcome.Ready)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun startupSettingsLoadIsNotBlockedByLongRunningDexKitWarmup() {
        val settingsWorker = Executors.newSingleThreadExecutor()
        val warmupWorker = Executors.newSingleThreadExecutor()
        val dispatcher = StartupTaskDispatcher(settingsWorker, warmupWorker)
        val warmupStarted = CountDownLatch(1)
        val releaseWarmup = CountDownLatch(1)
        val settingsFinished = CountDownLatch(1)
        try {
            dispatcher.dispatchOnServiceBind(
                loadSettingsTask = {
                    // ウォームアップの完了を待たずに UI 設定読み込みが即完了する
                    settingsFinished.countDown()
                },
                warmupTask = {
                    warmupStarted.countDown()
                    releaseWarmup.await(5, TimeUnit.SECONDS)
                },
            )
            assertTrue(warmupStarted.await(2, TimeUnit.SECONDS))
            assertTrue(settingsFinished.await(2, TimeUnit.SECONDS))
            releaseWarmup.countDown()
        } finally {
            settingsWorker.shutdownNow()
            warmupWorker.shutdownNow()
        }
    }

    @Test
    fun sevenRemoteHitsSkipCommitsAndChangesUseOneEditor() {
        val jar = temp.newFile("services.jar")
        val local = InMemorySharedPreferences()
        val remote = InMemorySharedPreferences()
        val features = InstallDexResolvers.ALL_FEATURES
        fun warmup() = DexKitProvider.warmupWithStore(
            features, jar, local, { remote },
            batchScanner = { missing -> missing.associateWith {
                DexKitProvider.ScanOutcome.Ready(mapOf("name" to it))
            } },
            logInfo = {}, logWarn = {},
        )
        warmup()
        assertEquals(1, local.commitCount.get())
        assertEquals(1, remote.commitCount.get())
        assertEquals(7, remote.all.size)
        warmup()
        assertEquals(1, remote.commitCount.get())
        val first = features.first()
        remote.edit().putString("$first|old", "old")
            .putString(DexFeatureCache.buildKey(first, jar), "missing")
            .remove(DexFeatureCache.buildKey(features.last(), jar)).apply()
        warmup()
        assertEquals(2, remote.commitCount.get())
        assertEquals(local.all, remote.all)
    }

    @Test
    fun staleWarmupCannotReattachDeadServiceOrReplaceNewConnection() {
        val first = DexKitProvider.nextConnection()
        val old = InMemorySharedPreferences()
        val current = InMemorySharedPreferences()
        assertTrue(DexKitProvider.attachRemote(first, old))
        val second = DexKitProvider.nextConnection()
        assertNull(DexKitProvider.remoteCache)
        assertFalse(DexKitProvider.attachRemote(first, old))
        assertTrue(DexKitProvider.attachRemote(second, current))
        assertFalse(DexKitProvider.attachRemote(first, old))
        assertTrue(DexKitProvider.remoteCache === current)
        DexKitProvider.nextConnection()
    }
}
