package net.ryuya_dev.installoptimization

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RegistrationLoadTest {
    private val initial = RegistrationLoad(100, mapOf(
        RegistrationLoad.TOTAL to CpuTimes(1000, 800),
        6 to CpuTimes(100, 90),
        7 to CpuTimes(100, 90),
    ))

    @Test
    fun requiresLowCpuLoadAndSpareCapacityOnEveryAddedCore() {
        val idle = RegistrationLoad(200, mapOf(
            RegistrationLoad.TOTAL to CpuTimes(1100, 880),
            6 to CpuTimes(110, 100),
            7 to CpuTimes(110, 98),
        ))
        assertTrue(idle.permits(initial, setOf(6, 7)))
        assertTrue(idle.copy(times = idle.times + (RegistrationLoad.TOTAL to CpuTimes(1100, 870)))
            .permits(initial, setOf(6, 7)))
        assertFalse(idle.copy(times = idle.times + (6 to CpuTimes(110, 96))).permits(initial, setOf(6, 7)))
        assertFalse(idle.copy(times = idle.times + (RegistrationLoad.TOTAL to CpuTimes(1100, 860)))
            .permits(initial, setOf(6, 7)))
        assertFalse(idle.copy(timestamp = 119).permits(initial, setOf(6, 7)))
        assertFalse(idle.copy(timestamp = 1200).permits(initial, setOf(6, 7)))
        assertFalse(idle.permits(initial, setOf(6, 8)))
    }

    @Test
    fun shortRegistrationWindowRequiresTwoTicksOnEachAddedCore() {
        val idle = RegistrationLoad(124, mapOf(
            RegistrationLoad.TOTAL to CpuTimes(1018, 817),
            6 to CpuTimes(102, 92),
            7 to CpuTimes(102, 92),
        ))
        assertTrue(idle.permits(initial, setOf(6, 7)))
        assertFalse(idle.copy(times = idle.times + (7 to CpuTimes(101, 91))).permits(initial, setOf(6, 7)))
        assertFalse(idle.copy(times = idle.times + (7 to CpuTimes(102, 91))).permits(initial, setOf(6, 7)))
    }

    @Test
    fun procStatTreatsIoWaitAsBusyAndIgnoresGuestFields() {
        val previous = RegistrationLoad.parse(100, sequenceOf(
            "cpu 10 0 20 80 0 0 0 0 40 0",
            "cpu6 5 0 10 40 0 0 0 0 20 0",
            "intr 0 0",
        ))
        val now = RegistrationLoad.parse(200, sequenceOf(
            "cpu 10 0 20 105 5 0 0 0 45 0",
            "cpu6 5 0 10 48 4 0 0 0 25 0",
            "intr 0 0",
        ))
        assertFalse(now.permits(previous, setOf(6)))
    }

    @Test
    fun rejectsExpiredSamplesBeforeReadingProc() {
        val sample = RegistrationLoad(50, emptyMap())
        assertFalse(sample.isUsableAt(49))
        assertTrue(sample.isUsableAt(70))
        assertTrue(sample.isUsableAt(1050))
        assertFalse(sample.isUsableAt(1051))
    }
}
