package net.ryuya_dev.installoptimization

import dev.ryuya.xposedkit.CrashGuardState
import dev.ryuya.xposedkit.CrashGuardStorage
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** DexPilot の SystemServerCrashGuard 動作を検証するユニットテスト。 */
class SystemServerCrashGuardTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun schedulerWaitsForDeadlineWithoutPollingAndCannotRestartAfterShutdown() {
        val healthy = CountDownLatch(1)
        val guard = SystemServerCrashGuard(
            stateFile = File(temp.root, "dexpilot_guard.properties"),
            fingerprintProvider = { "fp-1" },
            healthyDelayMs = 50_000L,
            logWarn = { _, _ -> },
            logInfo = { if (it.startsWith("CRASH_GUARD_HEALTHY")) healthy.countDown() },
        )
        try {
            assertNull(guard.currentSchedulerForTest())
            assertTrue(guard.beginAttempt(resetEpoch = 0L).allowed)
            assertNull(guard.currentSchedulerForTest())
            guard.scheduleHealthy()
            val scheduler = checkNotNull(guard.currentSchedulerForTest())
            assertFalse(scheduler.allowsCoreThreadTimeOut())
            assertTrue(scheduler.removeOnCancelPolicy)
            val pending = scheduler.queue.single() as ScheduledFuture<*>

            guard.shutdown()
            assertTrue(pending.isCancelled)
            assertTrue(scheduler.awaitTermination(3, TimeUnit.SECONDS))
            guard.scheduleHealthy()
            assertNull(guard.currentSchedulerForTest())
            assertEquals(1L, healthy.count)
        } finally {
            guard.shutdown()
        }
    }

    @Test
    fun pollsAfterMinimumDelayAndReleasesSchedulerWhenBootCompletesBeforeDeadline() {
        val minDelayMs = 20L
        val pollIntervalMs = 30L
        val firstCheck = CountDownLatch(1)
        val bootCompleted = AtomicBoolean(false)
        val checkTimes = mutableListOf<Long>()
        val healthy = CountDownLatch(1)
        val guard = SystemServerCrashGuard(
            stateFile = File(temp.root, "dexpilot_guard.properties"),
            fingerprintProvider = { "fp-1" },
            healthyDelayMs = 5_000L,
            logWarn = { _, _ -> },
            logInfo = { if (it.startsWith("CRASH_GUARD_HEALTHY")) healthy.countDown() },
            healthyMinDelayMs = minDelayMs,
            bootPollIntervalMs = pollIntervalMs,
            isBootCompleted = {
                checkTimes += System.nanoTime()
                val completed = bootCompleted.get()
                firstCheck.countDown()
                completed
            },
        )
        try {
            assertTrue(guard.beginAttempt(resetEpoch = 0L).state.pending)
            val scheduledAt = System.nanoTime()
            guard.scheduleHealthy()
            val scheduler = checkNotNull(guard.currentSchedulerForTest())
            assertTrue(firstCheck.await(2, TimeUnit.SECONDS))
            assertEquals(1L, healthy.count)

            bootCompleted.set(true)
            assertTrue(healthy.await(2, TimeUnit.SECONDS))
            assertNull(guard.currentSchedulerForTest())
            assertTrue(scheduler.awaitTermination(2, TimeUnit.SECONDS))
            assertTrue(checkTimes.size >= 2)
            assertTrue(checkTimes.first() - scheduledAt >= TimeUnit.MILLISECONDS.toNanos(minDelayMs))
            assertTrue(checkTimes.zipWithNext().all { (previous, next) ->
                next - previous >= TimeUnit.MILLISECONDS.toNanos(pollIntervalMs)
            })
        } finally {
            guard.shutdown()
        }
    }

    @Test
    fun cancelScheduledHealthyCancelsNextPollEvenIfBootCompletesLater() {
        val firstCheck = CountDownLatch(1)
        val bootCompleted = AtomicBoolean(false)
        val healthy = CountDownLatch(1)
        val guard = SystemServerCrashGuard(
            stateFile = File(temp.root, "dexpilot_guard.properties"),
            fingerprintProvider = { "fp-1" },
            healthyDelayMs = 5_000L,
            logWarn = { _, _ -> },
            logInfo = { if (it.startsWith("CRASH_GUARD_HEALTHY")) healthy.countDown() },
            healthyMinDelayMs = 20L,
            bootPollIntervalMs = 20L,
            isBootCompleted = {
                firstCheck.countDown()
                bootCompleted.get()
            },
        )
        try {
            assertTrue(guard.beginAttempt(resetEpoch = 0L).state.pending)
            guard.scheduleHealthy()
            val scheduler = checkNotNull(guard.currentSchedulerForTest())
            assertTrue(firstCheck.await(2, TimeUnit.SECONDS))

            // 同じワーカーで次の予約を取り消し、予約の取得と発火が競合しないようにする。
            val pending = scheduler.submit<ScheduledFuture<*>> {
                val nextPoll = scheduler.queue.single() as ScheduledFuture<*>
                guard.cancelScheduledHealthy()
                bootCompleted.set(true)
                nextPoll
            }.get(2, TimeUnit.SECONDS)
            assertTrue(pending.isCancelled)
            assertTrue(scheduler.queue.isEmpty())
            assertFalse(scheduler.isShutdown)
            assertFalse(healthy.await(100, TimeUnit.MILLISECONDS))
        } finally {
            guard.shutdown()
        }
    }

    @Test
    fun blocksAllHooksAfterThreeConsecutiveIncompleteStartupsWithinWindow() {
        val file = File(temp.root, "dexpilot_guard.properties")
        val now = AtomicLong(1_000_000L)
        val warnings = mutableListOf<String>()
        val guard =
            SystemServerCrashGuard(
                stateFile = file,
                moduleVersion = 56,
                fingerprintProvider = { "fp-1" },
                clockMs = { now.get() },
                healthyDelayMs = 50_000L,
                windowMs = 600_000L,
                maxFailures = 3,
                logWarn = { msg, _ -> warnings += msg },
                logInfo = {},
            )
        try {
            assertTrue(guard.beginAttempt(resetEpoch = 0L).allowed)
            now.addAndGet(30_000L)
            assertTrue(guard.beginAttempt(resetEpoch = 0L).allowed)
            now.addAndGet(30_000L)
            assertTrue(guard.beginAttempt(resetEpoch = 0L).allowed)
            now.addAndGet(30_000L)
            val blocked = guard.beginAttempt(resetEpoch = 0L)
            assertFalse(blocked.allowed)
            assertTrue(blocked.state.blocked)
            assertEquals(3, blocked.state.failures)

            now.addAndGet(30_000L)
            assertFalse(guard.beginAttempt(resetEpoch = 0L).allowed)
            assertTrue(warnings.any { it.contains("CRASH_GUARD_TRIPPED") })
        } finally {
            guard.shutdown()
        }
    }

    @Test
    fun resetsOnModuleVersionFingerprintAndManualEpochChange() {
        val file = File(temp.root, "dexpilot_guard.properties")
        val now = AtomicLong(2_000_000L)
        var version = 56
        var fingerprint = "fp-1"

        fun createGuard() =
            SystemServerCrashGuard(
                stateFile = file,
                moduleVersion = version,
                fingerprintProvider = { fingerprint },
                clockMs = { now.get() },
                logWarn = { _, _ -> },
                logInfo = {},
            )

        val guard1 = createGuard()
        try {
            repeat(3) {
                assertTrue(guard1.beginAttempt(resetEpoch = 0L).allowed)
                now.addAndGet(15_000L)
            }
            assertFalse(guard1.beginAttempt(resetEpoch = 0L).allowed)
        } finally {
            guard1.shutdown()
        }

        // モジュール版更新による自動解除
        version = 57
        val guard2 = createGuard()
        try {
            val afterVersion = guard2.beginAttempt(resetEpoch = 0L)
            assertTrue(afterVersion.allowed)
            assertTrue(afterVersion.resetTriggered)

            repeat(2) {
                now.addAndGet(15_000L)
                assertTrue(guard2.beginAttempt(resetEpoch = 0L).allowed)
            }
            now.addAndGet(15_000L)
            assertFalse(guard2.beginAttempt(resetEpoch = 0L).allowed)
        } finally {
            guard2.shutdown()
        }

        // Build.FINGERPRINT 更新による自動解除
        fingerprint = "fp-2"
        val guard3 = createGuard()
        try {
            val afterFingerprint = guard3.beginAttempt(resetEpoch = 0L)
            assertTrue(afterFingerprint.allowed)
            assertTrue(afterFingerprint.resetTriggered)

            repeat(2) {
                now.addAndGet(15_000L)
                assertTrue(guard3.beginAttempt(resetEpoch = 0L).allowed)
            }
            now.addAndGet(15_000L)
            assertFalse(guard3.beginAttempt(resetEpoch = 0L).allowed)

            // RemotePreferences の resetEpoch 更新による手動解除と、解除直後のクラッシュ計上維持
            now.addAndGet(15_000L)
            val afterManual = guard3.beginAttempt(resetEpoch = 1L)
            assertTrue(afterManual.allowed)
            assertTrue(afterManual.resetTriggered)
            assertEquals(1L, afterManual.state.resetEpoch)

            now.addAndGet(15_000L)
            val nextCrash = guard3.beginAttempt(resetEpoch = 1L)
            assertTrue(nextCrash.allowed)
            assertFalse(nextCrash.resetTriggered)
            assertEquals(1, nextCrash.state.failures)
        } finally {
            guard3.shutdown()
        }
    }

    @Test
    fun supportsDelayedHealthyCancellationOnHotReloadAndLogsIoWarnings() {
        val file = File(temp.root, "dexpilot_guard.properties")
        val now = AtomicLong(3_000_000L)
        val healthyLatch = CountDownLatch(1)
        val guard =
            SystemServerCrashGuard(
                stateFile = file,
                moduleVersion = 56,
                fingerprintProvider = { "fp-1" },
                clockMs = { now.get() },
                healthyDelayMs = 60L,
                logWarn = { _, _ -> },
                logInfo = { if (it.contains("CRASH_GUARD_HEALTHY")) healthyLatch.countDown() },
            )
        try {
            assertTrue(guard.beginAttempt(resetEpoch = 0L).allowed)
            guard.scheduleHealthy()
            guard.cancelScheduledHealthy()
            Thread.sleep(100L)
            assertEquals(1L, healthyLatch.count)

            // ホットリロード時は直前の未完了状態をクラッシュ扱いしない
            now.addAndGet(10_000L)
            val reloadAttempt = guard.beginAttempt(resetEpoch = 0L, isHotReload = true)
            assertTrue(reloadAttempt.allowed)
            assertEquals(0, reloadAttempt.state.failures)

            guard.scheduleHealthy()
            assertTrue(healthyLatch.await(2, TimeUnit.SECONDS))
        } finally {
            guard.shutdown()
        }

        val dir = temp.newFolder("unwritable_dir")
        val warnings = mutableListOf<String>()
        val ioGuard =
            SystemServerCrashGuard(
                stateFile = dir,
                moduleVersion = 56,
                fingerprintProvider = { "fp-1" },
                logWarn = { msg, _ -> warnings += msg },
                logInfo = {},
            )
        try {
            assertTrue(ioGuard.beginAttempt(resetEpoch = 0L).allowed)
            assertTrue(warnings.isNotEmpty())
        } finally {
            ioGuard.shutdown()
        }
    }

    @Test
    fun countsThroughWindowBoundaryAndClearsAttemptsOnHealthy() {
        val file = File(temp.root, "dexpilot_guard.properties")
        val reported = mutableListOf<SystemServerCrashGuard.GuardState>()
        var now = 10_000L
        val guard = SystemServerCrashGuard(
            stateFile = file,
            moduleVersion = 56,
            fingerprintProvider = { "fp-1" },
            clockMs = { now },
            windowMs = 1_000L,
            logWarn = { _, _ -> },
            logInfo = {},
            onStateReported = { reported += it },
        )
        try {
            val first = guard.beginAttempt(resetEpoch = 7L)
            assertTrue(first.allowed)
            assertFalse(first.resetTriggered)
            assertTrue(first.state.pending)
            assertEquals(now, first.state.pendingAtMs)
            assertEquals(0, first.state.failures)
            assertEquals(0L, first.state.windowStartMs)

            now += 500L
            assertEquals(1, guard.beginAttempt(resetEpoch = null).state.failures)
            now += 500L
            val boundary = guard.beginAttempt(resetEpoch = null)
            assertTrue(boundary.allowed)
            assertEquals(2, boundary.state.failures)
            assertEquals(10_000L, boundary.state.windowStartMs)

            now += 1L
            val restarted = guard.beginAttempt(resetEpoch = null)
            assertTrue(restarted.allowed)
            assertFalse(restarted.resetTriggered)
            assertEquals(first.state.copy(pendingAtMs = now), restarted.state)
            assertEquals(restarted.state, reported.last())

            guard.markHealthy()
            assertEquals(SystemServerCrashGuard.GuardState(56, "fp-1", 7L), reported.last())
            assertEquals(
                CrashGuardState(moduleVersion = 56, scopeSignature = "fp-1", resetEpoch = 7L),
                CrashGuardStorage.read(file, signatureKey = "fingerprint", fallbackSignatureKeys = emptyList()),
            )
        } finally {
            guard.shutdown()
        }
    }

    @Test
    fun hotReloadPreservesFailuresAndBlockUntilEpochReturnsToZero() {
        val logs = mutableListOf<String>()
        val guard = SystemServerCrashGuard(
            stateFile = File(temp.root, "dexpilot_guard.properties"),
            moduleVersion = 56,
            fingerprintProvider = { "fp-1" },
            clockMs = { 10_000L },
            maxFailures = 2,
            logWarn = { message, _ -> logs += message },
            logInfo = { logs += it },
        )
        try {
            assertTrue(guard.beginAttempt(resetEpoch = 7L).allowed)
            val second = guard.beginAttempt(resetEpoch = null)
            assertTrue(second.allowed)
            assertEquals(1, second.state.failures)
            assertEquals(second, guard.beginAttempt(resetEpoch = null, isHotReload = true))

            val blocked = guard.beginAttempt(resetEpoch = null)
            assertFalse(blocked.allowed)
            assertTrue(blocked.state.blocked)
            assertFalse(blocked.state.pending)
            assertEquals(0L, blocked.state.pendingAtMs)
            assertEquals(2, blocked.state.failures)
            assertEquals(blocked, guard.beginAttempt(resetEpoch = 7L, isHotReload = true))

            val reset = guard.beginAttempt(resetEpoch = 0L, isHotReload = true)
            assertTrue(reset.allowed)
            assertTrue(reset.resetTriggered)
            assertEquals(0L, reset.state.resetEpoch)
            assertEquals(0, reset.state.failures)
            assertEquals(1, guard.beginAttempt(resetEpoch = null).state.failures)
            assertEquals(
                listOf(
                    "CRASH_GUARD_INCOMPLETE_PREVIOUS",
                    "CRASH_GUARD_TRIPPED",
                    "CRASH_GUARD_BLOCKED",
                    "CRASH_GUARD_RESET",
                    "CRASH_GUARD_INCOMPLETE_PREVIOUS",
                ),
                logs.map { it.substringBefore(' ') },
            )
        } finally {
            guard.shutdown()
        }
    }

    @Test
    fun onlyConfirmedMatchingReportsAreHealthy() {
        val prefs = InMemorySharedPreferences()
        fun read(epoch: Long = 4L) = SystemServerCrashGuard.readReportedStatus(prefs, epoch, 64, "fp")
        fun report(pending: Boolean, version: Int = 64, blocked: Boolean = false) {
            assertTrue(DexKitProvider.saveGuardReport(prefs, pending, blocked, 3, version, "fp", 4L))
        }
        assertEquals(SystemServerCrashGuard.ReportedStatus.UNKNOWN, read())
        report(pending = true)
        assertEquals(SystemServerCrashGuard.ReportedStatus.UNKNOWN, read())
        report(pending = false, version = 63)
        assertEquals(SystemServerCrashGuard.ReportedStatus.UNKNOWN, read())
        report(pending = false, blocked = true)
        assertEquals(SystemServerCrashGuard.ReportedStatus.Blocked(3), read())
        assertEquals(SystemServerCrashGuard.ReportedStatus.RESET_PENDING, read(5))
        report(pending = false)
        assertEquals(SystemServerCrashGuard.ReportedStatus.Healthy, read())
    }
}
