package net.ryuya_dev.installoptimization

import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class CpuTimes(val total: Long, val idle: Long) {
    fun describeSince(previous: CpuTimes): String {
        val ticks = total - previous.total
        val busy = ticks - (idle - previous.idle)
        return "$busy/$ticks busy ticks"
    }

    fun isBelow(previous: CpuTimes, maximumBusyPercent: Int): Boolean {
        val delta = total - previous.total
        val idleDelta = idle - previous.idle
        // カーネルのカウンタは離散値なので、1 ティックでは余裕を判定できない。
        return delta >= 2 && idleDelta in 0..delta && (delta - idleDelta) * 100 <= delta * maximumBusyPercent
    }
}

internal data class RegistrationLoad(val timestamp: Long, val times: Map<Int, CpuTimes>) {
    fun isUsableAt(now: Long): Boolean = now - timestamp in 20..1_000

    fun permits(previous: RegistrationLoad, addedCores: Set<Int>): Boolean {
        if (!previous.isUsableAt(timestamp) || addedCores.isEmpty()) return false
        fun idle(cpu: Int, maximum: Int): Boolean {
            val start = previous.times[cpu] ?: return false
            return times[cpu]?.isBelow(start, maximum) == true
        }
        return idle(TOTAL, 30) && addedCores.all { idle(it, 20) }
    }

    companion object {
        const val TOTAL = -1
        private val fieldsSeparator = Regex("\\s+")

        fun parse(timestamp: Long, lines: Sequence<String>): RegistrationLoad {
            val times = buildMap {
                lines.takeWhile { it.startsWith("cpu") }.forEach { line ->
                    val fields = line.split(fieldsSeparator)
                    val cpu = if (fields[0] == "cpu") TOTAL else
                        fields[0].removePrefix("cpu").toIntOrNull() ?: return@forEach
                    val counters = fields.drop(1).take(8).mapNotNull(String::toLongOrNull)
                    if (counters.size == 8 && counters.all { it >= 0 }) {
                        put(cpu, CpuTimes(counters.sum(), counters[3]))
                    }
                }
            }
            return RegistrationLoad(timestamp, times)
        }
    }
}

internal class RegistrationBoost {
    private val firstSample = AtomicReference<RegistrationLoad?>(null)
    private val reportedFailure = AtomicBoolean()

    fun sample() {
        firstSample.set(runCatching { readLoad() }.onFailure { error ->
            if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "Could not sample registration CPU load", error)
        }.getOrNull())
    }

    fun <T> duringRegistration(action: () -> T): T {
        val before = firstSample.getAndSet(null) ?: run {
            skipped("no CPU sample")
            return action()
        }
        if (Thread.currentThread().name != "PackageManager") {
            skipped("unexpected thread: ${Thread.currentThread().name}")
            return action()
        }

        val move = runCatching { widenWhenIdle(before) }.onFailure { error ->
            if (reportedFailure.compareAndSet(false, true)) {
                Log.w(TAG, "Could not widen package registration CPU set", error)
            }
        }.getOrNull() ?: return action()

        try {
            return action()
        } finally {
            runCatching { move.close() }.onFailure { error ->
                Log.e(TAG, "Could not restore package registration CPU set", error)
            }
        }
    }

    private fun widenWhenIdle(before: RegistrationLoad): Closeable? {
        if (!before.isUsableAt(SystemClock.elapsedRealtime())) return skipped("expired CPU sample")
        val tid = Process.myTid()
        val task = File("/proc/self/task/$tid")
        val current = cpuset(task)
        if (current != "/foreground") return skipped("unexpected CPU set: $current")
        val foreground = cpuSet(File(FOREGROUND, "cpus").readText().trim())
        val wide = cpuSet(File(TOP_APP, "cpus").readText().trim())
        if (foreground.isEmpty() || !wide.containsAll(foreground) || allowed(task) != foreground) {
            return skipped("unexpected allowed CPU mask")
        }
        val added = wide - foreground
        val after = readLoad()
        if (!after.permits(before, added)) {
            if (Log.isLoggable(TAG, Log.DEBUG)) {
                val loads = (setOf(RegistrationLoad.TOTAL) + added).joinToString { core ->
                    val label = if (core == RegistrationLoad.TOTAL) "total" else "cpu$core"
                    val previous = before.times[core]
                    val current = after.times[core]
                    val load = if (previous == null || current == null) "missing" else current.describeSince(previous)
                    "$label: $load"
                }
                Log.d(TAG, "REGISTRATION_CPU_SKIPPED: ${after.timestamp - before.timestamp} ms ($loads)")
            }
            return null
        }

        val tidBytes = "$tid\n".toByteArray()
        val restore = FileOutputStream(File(FOREGROUND, "tasks"))
        try {
            FileOutputStream(File(TOP_APP, "tasks")).use { it.write(tidBytes) }
            check(cpuset(task) == "/top-app" && allowed(task) == wide)
        } catch (error: Exception) {
            try {
                restore.use { it.write(tidBytes) }
            } catch (restoreError: Exception) {
                error.addSuppressed(restoreError)
            }
            throw error
        }
        Log.i(TAG, "REGISTRATION_CPU_WIDENED")
        return Closeable {
            restore.use {
                val current = runCatching { cpuset(task) }.getOrNull()
                if (current == "/top-app" || current == null) it.write(tidBytes)
            }
            Log.i(TAG, "REGISTRATION_CPU_RESTORED")
        }
    }

    private fun skipped(reason: String): Nothing? {
        if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "REGISTRATION_CPU_SKIPPED: $reason")
        return null
    }

    private fun readLoad(): RegistrationLoad = File("/proc/stat").useLines {
        RegistrationLoad.parse(SystemClock.elapsedRealtime(), it)
    }

    private fun cpuset(task: File): String? = File(task, "cgroup").useLines { lines ->
        lines.map { it.split(':', limit = 3) }
            .firstOrNull { it.size == 3 && "cpuset" in it[1].split(',') }
            ?.get(2)
    }

    private fun allowed(task: File): Set<Int> = File(task, "status").useLines { lines ->
        cpuSet(lines.firstOrNull { it.startsWith("Cpus_allowed_list:") }.orEmpty().substringAfter(':').trim())
    }

    private fun cpuSet(value: String) = CpuProfiles.cpuIds(value).toSet()

    companion object {
        const val KEY = "idle_registration_boost"
        private const val FOREGROUND = "/dev/cpuset/foreground"
        private const val TOP_APP = "/dev/cpuset/top-app"
    }
}
