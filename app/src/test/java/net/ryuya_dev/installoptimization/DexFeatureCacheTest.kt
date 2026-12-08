package net.ryuya_dev.installoptimization

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** DexFeatureCache のキー構成・非同期 IPC 解決・ディスク永続化を検証するユニットテスト。 */
class DexFeatureCacheTest {
    @get:Rule val temp = TemporaryFolder()

    @Before
    fun setUp() {
        DexFeatureCache.resetForTest()
        DexFeatureCache.logWarn = { _, _ -> }
        DexFeatureCache.logInfo = {}
        DexFeatureCache.logDebug = {}
    }

    @After
    fun tearDown() {
        DexFeatureCache.resetForTest()
    }

    @Test
    fun buildKeyIncludesSchemaVersionAndFingerprint() {
        val jar = temp.newFile("services.jar").apply { writeText("services") }
        val key1 =
            DexFeatureCache.buildKey(
                feature = InstallDexResolvers.FEATURE_INSTALL_DEXOPT,
                jar = jar,
                moduleVersion = 56,
                fingerprint = "vendor/device/fp1",
                schemaVersion = 2,
            )
        val key2 =
            DexFeatureCache.buildKey(
                feature = InstallDexResolvers.FEATURE_INSTALL_DEXOPT,
                jar = jar,
                moduleVersion = 56,
                fingerprint = "vendor/device/fp2",
                schemaVersion = 2,
            )
        val key3 =
            DexFeatureCache.buildKey(
                feature = InstallDexResolvers.FEATURE_INSTALL_DEXOPT,
                jar = jar,
                moduleVersion = 56,
                fingerprint = "vendor/device/fp1",
                schemaVersion = 3,
            )
        assertTrue(key1.contains("|s2|"))
        assertTrue(key1.contains("|vendor/device/fp1|"))
        assertNotEquals(key1, key2)
        assertNotEquals(key1, key3)
    }

    @Test
    fun cacheMissAcrossAllSevenFeaturesReturnsImmediatelyAndResolvesInBackground() {
        val jar = temp.newFile("services.jar").apply { writeText("jar-content") }
        val diskFile = File(temp.root, "dexpilot_dexkit.properties")
        val worker = Executors.newSingleThreadExecutor()
        val releaseIpc = CountDownLatch(1)
        val completed = CountDownLatch(InstallDexResolvers.ALL_FEATURES.size)
        val calls = AtomicInteger(0)
        val callerThread = Thread.currentThread().name
        val workerThreads = CopyOnWriteArrayList<String>()

        DexFeatureCache.cacheFile = diskFile
        DexFeatureCache.fingerprintProvider = { "fp-7" }
        DexFeatureCache.backgroundExecutorOverride = Executor { task ->
            worker.execute {
                task.run()
                completed.countDown()
            }
        }
        DexFeatureCache.providerInvoker = { feature ->
            workerThreads += Thread.currentThread().name
            calls.incrementAndGet()
            releaseIpc.await(3, TimeUnit.SECONDS)
            DexFeatureCache.CachedEntry(
                ready = true,
                bindings = mapOf("target" to "resolved.$feature"),
            )
        }

        try {
            // 全 7 機能のキャッシュミスがすべて同期ブロックせず即座に null を返す
            for (feature in InstallDexResolvers.ALL_FEATURES) {
                assertNull(DexFeatureCache.resolve(feature, jar.path))
                // 同一キーの重複要求はバックグラウンドキューへ二重投入されない
                assertNull(DexFeatureCache.resolve(feature, jar.path))
            }

            releaseIpc.countDown()
            assertTrue(completed.await(3, TimeUnit.SECONDS))
            assertEquals(InstallDexResolvers.ALL_FEATURES.size, calls.get())
            assertFalse(workerThreads.contains(callerThread))

            for (feature in InstallDexResolvers.ALL_FEATURES) {
                assertEquals(
                    mapOf("target" to "resolved.$feature"),
                    DexFeatureCache.resolve(feature, jar.path),
                )
                val key = DexFeatureCache.buildKey(feature, jar)
                val fromDisk = DexFeatureCache.readDisk(key)
                assertEquals(mapOf("target" to "resolved.$feature"), fromDisk?.bindings)
            }
        } finally {
            worker.shutdownNow()
        }
    }
}
