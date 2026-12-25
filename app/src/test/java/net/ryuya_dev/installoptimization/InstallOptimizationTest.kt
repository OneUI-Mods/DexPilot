package net.ryuya_dev.installoptimization

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallOptimizationTest {
    @Test
    fun installModesPreserveExplicitFiltersAndOtherReasons() {
        assertEquals(null, InstallMode.STOCK.filter(null, "install", "speed-profile"))
        assertEquals("skip", InstallMode.FAST.filter(null, "install", "speed-profile"))
        assertEquals("skip", InstallMode.FAST.filter(null, "install-bulk", "speed-profile"))
        assertEquals("skip", InstallMode.FAST.filter(null, "install", "verify"))
        assertEquals(null, InstallMode.FAST.filter("verify", "install", "verify"))
        assertEquals(null, InstallMode.FAST.filter(null, "install", "speed"))
        assertEquals(null, InstallMode.FAST.filter(null, "bg-dexopt", "speed-profile"))
        assertEquals(null, InstallMode.FAST.filter(null, "install-spqr", "speed-profile"))
        assertEquals("skip", InstallMode.NO_PRECOMPILE.filter(null, "install", "verify"))
        assertEquals("skip", InstallMode.COMPILE_AFTER.filter(null, "install-bulk", "speed-profile"))
        assertEquals(null, InstallMode.COMPILE_AFTER.filter("speed", "install", "speed"))
        assertEquals(null, InstallMode.NO_PRECOMPILE.filter(null, "bg-dexopt", "speed-profile"))
    }

    @Test
    fun retainsLegacyFastModeAndTreatsUnknownChoicesAsStandard() {
        assertEquals(InstallMode.FAST, InstallMode.fromStored(null, true))
        assertEquals(InstallMode.STOCK, InstallMode.fromStored(null, false))
        assertEquals(InstallMode.NO_PRECOMPILE, InstallMode.fromStored("no_precompile", true))
        assertEquals(InstallMode.STOCK, InstallMode.fromStored("unsupported", true))
    }

    @Test
    fun schedulesOnlyOneCompilationForSuccessfulSessions() {
        val sessions = DeferredSessions()
        assertTrue(sessions.remember(3, 100))
        assertFalse(sessions.finish(3, false, now = 105))
        assertFalse(sessions.finish(3, true, now = 105))
        assertTrue(sessions.remember(4, 102))
        assertTrue(sessions.finish(4, true, now = 105))
        assertFalse(sessions.finish(4, true, now = 105))
        assertTrue(sessions.remember(5, 103))
        assertFalse(sessions.hasActive(1_300_000))
        assertTrue(sessions.finish(6, true, allowUntracked = true, now = 105))
        assertFalse(sessions.finish(6, true, allowUntracked = true, now = 105))
        assertFalse(sessions.finish(7, false, allowUntracked = true, now = 105))
    }

    @Test
    fun queuedCompilationWaitsForConcurrentInstallsAndRestartsTheQuietWindow() {
        val window = DeferredInstallWindow(quietMs = 2_500, sessionTimeoutMs = 10_000)
        window.finish(1, 100, queuedCompilation = true)
        assertEquals(2_500L, window.remaining(100))
        window.begin(2, 1_000)
        window.begin(3, 1_200)
        window.finish(2, 2_000, queuedCompilation = true)
        assertEquals(9_200L, window.remaining(2_000))
        window.finish(3, 4_000, queuedCompilation = false)
        assertEquals(2_500L, window.remaining(4_000))
        assertEquals(0L, window.remaining(6_500))
        window.finish(3, 6_501, queuedCompilation = false)
        assertEquals(0L, window.remaining(6_501))
    }

    @Test
    fun anAbandonedInstallEventuallyStopsHoldingTheQueue() {
        val window = DeferredInstallWindow(quietMs = 2_500, sessionTimeoutMs = 10_000)
        window.begin(1, 1_000)
        window.finish(2, 2_000, queuedCompilation = true)
        assertEquals(1L, window.remaining(10_999))
        assertEquals(0L, window.remaining(11_000))
    }

    @Test
    fun combinesSearchTermsAndCompilationState() {
        val app = InstalledApp("dev.example.demo", "検索 Demo App", DexStatus.UNCOMPILED)
        assertTrue(app.matches(appSearchTerms("  検索\u3000EXAMPLE\tAPP  "), DexStatus.UNCOMPILED))
        assertFalse(app.matches(appSearchTerms("検索 missing"), null))
        assertFalse(app.matches(appSearchTerms("Demo"), DexStatus.FULL))
        assertTrue(app.matches(appSearchTerms("   "), null))
        assertTrue(app.matches(appSearchTerms(null), DexStatus.UNCOMPILED))
        DexStatus.entries.forEach { status ->
            assertEquals(status == DexStatus.UNCOMPILED, app.matches(emptyList(), status))
        }
    }

    @Test
    fun batchForIncompleteAppsIncludesOnlyPartialAndUncompiledStates() {
        val installed = DexStatus.entries.map { InstalledApp("dev.example." + it.name, it.name, it) }
        assertEquals(
            listOf(DexStatus.PARTIAL, DexStatus.UNCOMPILED),
            installed.filter { it.canCompilePartialOrUncompiled }.map { it.status },
        )
    }

    @Test
    fun verificationOnlyAppsAreExcludedFromManualAndBatchCompilation() {
        for (restriction in DexRestriction.entries) {
            val app = InstalledApp("dev.example.demo", "Demo", DexStatus.UNCOMPILED, restriction)
            assertFalse(app.canCompile)
            assertFalse(app.canCompilePartialOrUncompiled)
        }
    }

    @Test
    fun compilationResultSeparatesAotFromVerificationAndSkippedRuns() {
        val speed = "DexContainerFileDexoptResult{primaryAbi=true, actualCompilerFilter=speed, status=PERFORMED}"
        val verify = speed.replace("speed", "verify")
        assertEquals(CompileResult.COMPILED, ArtStatusParser.compileResult("$speed\nFinal Status: PERFORMED"))
        assertEquals(CompileResult.VERIFIED_ONLY, ArtStatusParser.compileResult("$verify\nFinal Status: PERFORMED"))
        assertEquals(CompileResult.UNCHANGED, ArtStatusParser.compileResult("Final Status: SKIPPED"))
        assertEquals(CompileResult.FAILED, ArtStatusParser.compileResult("Final Status: CANCELLED"))
        assertEquals(CompileResult.FAILED, ArtStatusParser.compileResult("Final Status: FAILED"))
    }

    @Test
    fun readsThePrimaryAbiAcrossAllSplitsButIgnoresSecondaryDex() {
        val dump = """
            [test.full]
              path: /data/base.apk
                arm64: [status=speed] [reason=cmdline] [primary-abi]
                arm: [status=verify] [reason=install]
            [test.profile]
              path: /data/base.apk
                arm64: [status=speed-profile] [reason=install-dm] [primary-abi]
            [test.partial]
              path: /data/base.apk
                arm64: [status=speed-profile] [reason=install] [primary-abi]
              path: /data/feature.apk
                arm64: [status=verify] [reason=vdex] [primary-abi]
            [test.uncompiled]
              path: /data/base.apk
                arm64: [status=run-from-apk] [reason=unknown] [primary-abi]
              known secondary dex files:
                arm64: [status=speed] [reason=cmdline] [primary-abi]
            [test.unknown]
        """.trimIndent()
        assertEquals(mapOf(
            "test.full" to DexStatus.FULL,
            "test.profile" to DexStatus.PROFILE,
            "test.partial" to DexStatus.PARTIAL,
            "test.uncompiled" to DexStatus.UNCOMPILED,
            "test.unknown" to DexStatus.UNKNOWN,
        ), ArtStatusParser.parse(dump))
        dump.reader().buffered().use { reader ->
            assertEquals(ArtStatusParser.parse(dump), ArtStatusParser.parse(reader.lineSequence().constrainOnce()))
        }
    }

    @Test
    fun independentCpuProfilesAllowEightAndTenCores() {
        val baseline = CpuWorkload.entries.associateWith { CpuLimit("", "") }
        val selection = mapOf(CpuWorkload.INSTALL to 8, CpuWorkload.AFTER_INSTALL to 2, CpuWorkload.BATCH to 10)
        val plan = CpuProfiles.plan(baseline, selection, (0..9).toList())
        assertEquals(CpuLimit("8", "0,1,2,3,4,5,6,7"), plan[CpuWorkload.INSTALL])
        assertEquals(CpuLimit("2", "0,1"), plan[CpuWorkload.AFTER_INSTALL])
        assertEquals(CpuLimit("10", "0,1,2,3,4,5,6,7,8,9"), plan[CpuWorkload.BATCH])
        assertEquals(baseline, CpuProfiles.plan(baseline, emptyMap(), (0..9).toList()))
    }

    @Test
    fun defaultSlotsDoNotInheritTheBatchCap() {
        val baseline = CpuWorkload.entries.associateWith { CpuLimit("", "") } +
            (CpuWorkload.BATCH to CpuLimit("8", "0,1,2,3,4,5,6,7"))
        val limited = CpuProfiles.plan(baseline, mapOf(CpuWorkload.BATCH to 1), (0..9).toList())
        assertEquals(CpuLimit("8", "0,1,2,3,4,5,6,7"), limited[CpuWorkload.INSTALL])
        assertEquals(CpuLimit("8", "0,1,2,3,4,5,6,7"), limited[CpuWorkload.AFTER_INSTALL])
        assertEquals(CpuLimit("1", "0"), limited[CpuWorkload.BATCH])
    }

    @Test
    fun cpuRouteRestoresOnlyAfterRestartWithMatchingBaseline() {
        val baseline = CpuWorkload.entries.associateWith { CpuLimit("", "") }
        val applied = CpuProfiles.plan(baseline, mapOf(CpuWorkload.INSTALL to 2, CpuWorkload.BATCH to 4), (0..7).toList())
        val route = CpuRoute("12345678-0000-0000-0000-000000000001", baseline, applied)
        val restarted = "12345678-0000-0000-0000-000000000002"
        val properties = CpuRoute.properties(baseline).toMutableMap()
        fun restore(boot: String, online: List<Int> = (0..7).toList()) =
            route.restore(boot, online, properties::getValue, properties::set)

        assertEquals(CpuRestoreResult.EXTERNAL_CHANGE, restore(route.boot))
        assertEquals(CpuRestoreResult.TEMPORARILY_UNAVAILABLE, restore(restarted, listOf(0, 1)))
        assertEquals(CpuRoute.properties(baseline), properties)
        val customized = CpuWorkload.INSTALL.threadsProperty
        properties[customized] = "7"
        assertEquals(CpuRestoreResult.EXTERNAL_CHANGE, restore(restarted))
        assertEquals("7", properties[customized])

        properties[customized] = ""
        assertEquals(CpuRestoreResult.RESTORED, restore(restarted))
        assertEquals(CpuRoute.properties(applied), properties)
        assertEquals(CpuRestoreResult.ALREADY_APPLIED, restore(restarted))
    }

    @Test
    fun failedBootRestoreRollsBackOnlyPropertiesItWrote() {
        val baseline = CpuWorkload.entries.associateWith { CpuLimit("", "") }
        val applied = CpuProfiles.plan(baseline, mapOf(CpuWorkload.INSTALL to 3), (0..7).toList())
        val route = CpuRoute("12345678-0000-0000-0000-000000000001", baseline, applied)
        val original = CpuRoute.properties(baseline)
        val properties = original.toMutableMap()
        val failure = runCatching {
            route.restore("12345678-0000-0000-0000-000000000002", (0..7).toList(), properties::getValue) { name, value ->
                check(name != CpuWorkload.INSTALL.threadsProperty)
                properties[name] = value
            }
        }
        assertTrue(failure.isFailure)
        assertEquals(original, properties)
    }

    @Test
    fun rootCommandWaitDrainsOutputAndReapsTimedOutProcess() {
        val successful = ProcessBuilder("sh", "-c", "printf success").start()
        assertEquals("success", RootShell.await(successful, 2).requireSuccess())
        assertFalse(successful.isAlive)

        val sleeping = ProcessBuilder("sh", "-c", "exec sleep 60").start()
        assertTrue(runCatching { RootShell.await(sleeping, 0) }.isFailure)
        assertFalse(sleeping.isAlive)
    }

    @Test
    fun cpuRangesAreValidatedAndExpandedWithoutDuplicates() {
        assertEquals(listOf(0, 1, 4, 5), CpuProfiles.cpuIds("0-1,4,5,5"))
        assertEquals(emptyList<Int>(), CpuProfiles.cpuIds("0-1000"))
        assertEquals(emptyList<Int>(), CpuProfiles.cpuIds("0,garbage"))
    }

    @Test
    fun streamingCombinesRepeatedHeadersAndMixedPrimarySplits() {
        val lines = sequenceOf(
            "[example.mixed]", "arm64: [status=speed] [primary-abi]",
            "[example.unknown]", "arm64: [status=other] [primary-abi]",
            "[example.mixed]", "arm64: [status=speed-profile] [primary-abi]",
            "[example.unknown]", "arm64: [status=verify] [primary-abi]",
        )
        assertEquals(mapOf("example.mixed" to DexStatus.PROFILE, "example.unknown" to DexStatus.UNKNOWN),
            ArtStatusParser.parse(lines.constrainOnce()))
    }

    @Test
    fun verifiedSplitDoesNotOverrideAnActualCompilation() {
        val verify = "DexContainerFileDexoptResult{actualCompilerFilter=verify, status=PERFORMED}"
        val speed = verify.replace("verify", "speed")
        assertEquals(CompileResult.COMPILED, ArtStatusParser.compileResult("$verify\n$speed\nFinal Status: PERFORMED"))
        assertEquals(CompileResult.VERIFIED_ONLY, ArtStatusParser.compileResult(
            verify.replace("PERFORMED", "SKIPPED") + "\nFinal Status: SKIPPED"))
    }

    @Test
    fun shellRejectsInvalidPackageNamesAndPrioritiesBeforeStartingSu() {
        for (name in listOf("", "example..invalid", "example.invalid name", "example.invalid\n")) {
            assertTrue(runCatching { RootShell.compile(name, null) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertTrue(runCatching {
            RootShell.compile("example.valid", "unknown")
        }.exceptionOrNull() is IllegalArgumentException)
    }
}
