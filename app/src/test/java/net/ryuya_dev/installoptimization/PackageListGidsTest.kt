package net.ryuya_dev.installoptimization

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PackageListGidsTest {
    @Test
    fun reusesStockResultForTheSameUidAndSnapshotWithoutSharingArrays() {
        var state = Any()
        var calls = 0
        val cache = GidSnapshotMemo { state }
        val first = cache.get(1000) { calls++; intArrayOf(3, 8) } as IntArray
        first[0] = 9
        val second = cache.get(1000) { calls++; intArrayOf(4) } as IntArray
        assertArrayEquals(intArrayOf(3, 8), second)
        second[0] = 10
        assertArrayEquals(intArrayOf(3, 8), cache.get(1000) { error("expected memoized result") } as IntArray)
        assertEquals(1, calls)
        assertEquals(2, cache.hits)
        state = Any()
        assertArrayEquals(intArrayOf(4), cache.get(1000) { calls++; intArrayOf(4) } as IntArray)
        assertEquals(2, calls)
    }

    @Test
    fun discardsAComputationThatRacedASnapshotChange() {
        var state = Any()
        val cache = GidSnapshotMemo { state }
        cache.get(1000) {
            state = Any()
            intArrayOf(3)
        }
        assertArrayEquals(intArrayOf(4), cache.get(1000) { intArrayOf(4) } as IntArray)
        assertEquals(0, cache.hits)
    }

    @Test
    fun reusesOnlyUnchangedPermissionInputsAcrossSaves() {
        val definitions = mapOf("group" to PermissionGidDefinition(listOf(20), false))
        val flags = Any()
        val gids = intArrayOf(10)
        val first = GidSaveResults(definitions, gids)
        first.record(1000, flags, intArrayOf(10, 20))
        first.record(1001, null, intArrayOf(10))
        val warm = GidSaveResults(definitions.toMap(), gids.copyOf(), first.finish())
        val hit = warm.get(1000, flags)!!
        assertArrayEquals(intArrayOf(10, 20), hit)
        hit[0] = 42
        assertArrayEquals(intArrayOf(10, 20), warm.get(1000, flags))
        assertArrayEquals(intArrayOf(10), warm.get(1001, null))
        assertEquals(null, warm.get(1000, Any()))
        assertEquals(null, GidSaveResults(mapOf("group" to PermissionGidDefinition(listOf(20), true)), gids, first).get(1000, flags))
        assertEquals(null, GidSaveResults(definitions, intArrayOf(11), first).get(1000, flags))
        assertEquals(2, warm.fromPreviousSave)
    }

    @Test
    fun reusesCurrentGenerationOnlyAfterTheUidWasChecked() {
        val flags = Any()
        val first = GidSaveResults(emptyMap(), intArrayOf(7))
        first.record(1000, flags, intArrayOf(7, 9))
        val second = GidSaveResults(emptyMap(), intArrayOf(7), first.finish())
        assertEquals(null, second.getInCurrentGeneration(1000))
        val matched = second.get(1000, flags)!!
        matched[0] = 10
        val sameGeneration = second.getInCurrentGeneration(1000)!!
        assertArrayEquals(intArrayOf(7, 9), sameGeneration)
        sameGeneration[0] = 11
        assertArrayEquals(intArrayOf(7, 9), second.getInCurrentGeneration(1000))
        assertEquals(null, GidSaveResults(emptyMap(), intArrayOf(7), second.finish()).getInCurrentGeneration(1000))
    }

    @Test
    fun boundsRetainedResultsAndDoesNotKeepOlderSaves() {
        val definitions = mapOf("group" to PermissionGidDefinition(listOf(20), false))
        val flags = Any()
        val cold = GidSaveResults(definitions, intArrayOf(), limit = 1)
        cold.record(11, flags, intArrayOf(1))
        cold.record(22, flags, intArrayOf(2))
        val next = GidSaveResults(definitions, intArrayOf(), cold.finish())
        assertEquals(null, next.get(22, flags))
        val later = GidSaveResults(definitions, intArrayOf(), next.finish())
        assertEquals(null, later.get(11, flags))
    }
}
