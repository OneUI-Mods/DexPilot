package net.ryuya_dev.installoptimization

import android.os.CancellationSignal
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeferredDexoptTest {
    private var now = 100L
    private val compiler = object : DeferredCompiler {
        override fun permitsParallel() = false
        override fun compile(packageName: String, signal: CancellationSignal): DeferredArtResult =
            error("除外されたパッケージが投入された")
    }

    private fun queue(saved: ByteArray = byteArrayOf()) =
        DeferredDexopt(compiler, { true }, clock = { now }, exclusions = saved)

    @Test
    fun reloadRefusedThroughoutInstallationAndDuplicateFinishExcludedAfterReload() {
        val original = queue()
        val saved = try {
            original.begin(123, { "example.module" }) { true }
            assertFalse(original.remember(123))
            assertFalse(original.allowReload())
            original.finish(123, 1, { true }, { "example.module" }, { false })
            assertTrue(original.allowReload())
            original.savedExclusions()
        } finally {
            original.shutdown()
        }
        val reloaded = queue(saved)
        try {
            assertFalse(reloaded.remember(123))
            reloaded.finish(123, 1, { true }, { "example.module" }, { false })
            reloaded.finish(124, 1, { true }, { "example.module" }, { false })
            assertTrue(reloaded.allowReload())
            reloaded.cancelReloadFreeze()
            now += 1_200_001
            assertTrue(reloaded.remember(123))
        } finally {
            reloaded.shutdown()
        }
    }

    @Test
    fun finishRechecksExclusionEvenWhenBeginWasMissedOrTracked() {
        val queue = queue()
        try {
            assertTrue(queue.remember(15))
            queue.finish(15, 1, { true }, { "example.module" }, { true })
            queue.finish(16, 1, { true }, { "example.other" }, { true })
            assertFalse(queue.remember(15))
            assertFalse(queue.remember(16))
            assertTrue(queue.allowReload())
        } finally {
            queue.shutdown()
        }
    }

    @Test
    fun ordinarySuccessfulInstallStillQueuesCompilation() {
        val queue = queue()
        try {
            queue.begin(13) { false }
            assertFalse(queue.allowReload())
            queue.finish(13, 1, { true }, { "example.ordinary" }, { false })
            assertFalse(queue.allowReload())
        } finally {
            queue.shutdown()
        }
    }

    @Test
    fun replacingQueuedAppWithHotReloadModuleRemovesPreviousJob() {
        val queue = queue()
        try {
            queue.finish(1, 1, { true }, { "example.upgrade" }, { false })
            assertFalse(queue.allowReload())
            queue.begin(2, { "example.upgrade" }) { true }
            // 終了時に APK の元のパスが消えていても、古い待機分は復活させない。
            queue.finish(2, 1, { true }, { "example.upgrade" }, { false })
            assertTrue(queue.allowReload())
        } finally {
            queue.shutdown()
        }
    }

    @Test
    fun ordinaryReplacementClearsPackageExclusionButPreservesOldSession() {
        val sessions = DeferredSessions()
        sessions.exclude(10, now, "example.replacement")
        sessions.beginOrdinary(11, "example.replacement")
        val restored = DeferredSessions(sessions.snapshot(now))
        assertFalse(restored.isExcluded(11, "example.replacement", now))
        assertFalse(restored.remember(10, now))
        assertTrue(restored.remember(11, now))
    }
}
