package net.ryuya_dev.installoptimization

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompileRunTest {
    private val apps = listOf("first", "second", "third").map {
        InstalledApp("example.$it", it, DexStatus.UNCOMPILED)
    }

    @Test
    fun timeoutInterruptsRootWaitAndPreservesCurrentAndLaterPackages() {
        val request = CompileRun(apps, true)
        val worker = Executors.newSingleThreadExecutor()
        val waiting = CountDownLatch(1)
        val process = ProcessBuilder("sh", "-c", "exec sleep 60").start()
        val started = mutableListOf<String>()
        val finished = mutableListOf<CompileSummary>()
        try {
            val result = worker.submit<CompileSummary> {
                request.execute({ null }, { name, _ ->
                    started.add(name)
                    if (started.size == 2) {
                        waiting.countDown()
                        RootShell.await(process, 30)
                    }
                    CompileResult.COMPILED
                }, {}, { finished.add(it) }, {})
            }
            assertTrue(waiting.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("example.second", "example.third"), request.timeout())
            val summary = result.get(5, TimeUnit.SECONDS)
            assertTrue(request.timedOut)
            assertFalse(process.isAlive)
            assertEquals(listOf("example.first", "example.second"), started)
            assertEquals(CompileSummary(1, 0, 0, true), summary)
            assertEquals(listOf(summary), finished)
        } finally {
            process.destroyForcibly()
            worker.shutdownNow()
        }
    }

    @Test
    fun timeoutBeforeWorkerStartsSuppressesEverySubmission() {
        val request = CompileRun(apps, true)
        assertEquals(apps.map { it.packageName }, request.timeout())
        var calls = 0
        var finishes = 0
        request.execute({ calls++; null }, { _, _ -> calls++; CompileResult.FAILED },
            { calls++ }, { finishes++ }, { calls++ })
        assertEquals(0, calls)
        assertEquals(1, finishes)
    }

    @Test
    fun failedUpdatesDoNotAbortCompilationAndFailedFinishStopsService() {
        val request = CompileRun(apps, true)
        val updates = mutableListOf<Int>()
        val finishes = mutableListOf<CompileSummary>()
        var stops = 0
        val summary = request.execute(
            priority = { null },
            compile = { _, _ -> CompileResult.VERIFIED_ONLY },
            update = { updates.add(it.done); error("進捗通知に失敗") },
            finish = { finishes.add(it); error("終了通知に失敗") },
            stopService = { stops++ },
        )
        assertEquals(listOf(0, 1, 2), updates)
        assertEquals(CompileSummary(0, 0, 0, false, 3), summary)
        assertEquals(listOf(summary), finishes)
        assertEquals(1, stops)
    }

    @Test
    fun manualStopWaitsForCurrentResult() {
        val request = CompileRun(apps, true)
        val result = request.execute({ null }, { _, _ ->
            request.stopAfterCurrent = true
            CompileResult.COMPILED
        }, {}, {}, {})
        assertEquals(CompileSummary(1, 0, 0, true), result)
    }
}
