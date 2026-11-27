package dev.ryuya.installoptimization

import android.content.Context
import android.content.SharedPreferences
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.File

internal enum class CpuWorkload(val key: String, prefix: String, val priority: Int, val commandPriority: String) {
    INSTALL("install", "restore-", 80, "PRIORITY_INTERACTIVE_FAST"),
    AFTER_INSTALL("after", "background-", 40, "PRIORITY_BACKGROUND"),
    BATCH("batch", "", 60, "PRIORITY_INTERACTIVE");

    val threadsProperty = "dalvik.vm.${prefix}dex2oat-threads"
    val cpuProperty = "dalvik.vm.${prefix}dex2oat-cpu-set"
    val savedThreads = "cpu_${key}_threads"
    val savedCpus = "cpu_${key}_set"
}

internal data class CpuLimit(val threads: String, val cpus: String)
internal data class CpuSelection(
    val maximum: Int = CpuProfiles.onlineCoreCount(),
    val limits: Map<CpuWorkload, Int> = emptyMap(),
) {
    fun count(workload: CpuWorkload) = limits[workload] ?: 0
}

internal object CpuRouting {
    private const val SEPARATE = "separate_cpu_profiles"
    private val background = CpuWorkload.AFTER_INSTALL

    fun publish(settings: SharedPreferences, values: Map<CpuWorkload, CpuLimit>?): Boolean {
        val editor = settings.edit().putBoolean(SEPARATE, values != null)
            .remove(InstallMode.CPU_THREADS).remove(InstallMode.CPU_SET)
        CpuWorkload.entries.forEach { workload ->
            val value = values?.getValue(workload)
            editor.putString(workload.savedThreads, value?.threads)
            editor.putString(workload.savedCpus, value?.cpus)
        }
        return editor.commit()
    }

    fun installPriority(settings: SharedPreferences, property: (String) -> String?): Int? {
        if (settings.getBoolean(SEPARATE, false)) {
            val matches = CpuWorkload.entries.all { workload ->
                settings.getString(workload.savedThreads, null) == property(workload.threadsProperty) &&
                    settings.getString(workload.savedCpus, null) == property(workload.cpuProperty)
            }
            return CpuWorkload.INSTALL.priority.takeIf { matches }
        }
        val legacyThreads = settings.getString(InstallMode.CPU_THREADS, "").orEmpty()
        val legacyCpus = settings.getString(InstallMode.CPU_SET, "").orEmpty()
        return background.priority.takeIf {
            legacyThreads.isNotEmpty() && legacyCpus.isNotEmpty() &&
                property(background.threadsProperty) == legacyThreads && property(background.cpuProperty) == legacyCpus
        }
    }
}

internal class CpuProfiles(context: Context) {
    private val saved = context.getSharedPreferences("cpu_profiles", Context.MODE_PRIVATE)

    private data class Owned(
        val boot: String,
        val before: Map<CpuWorkload, CpuLimit>,
        val applied: Map<CpuWorkload, CpuLimit>,
        val limits: Map<CpuWorkload, Int>,
        val legacy: Boolean = false,
    )
    private data class Live(val boot: String, val values: Map<CpuWorkload, CpuLimit>, val online: List<Int>)

    @Synchronized
    fun selection(): CpuSelection {
        if (!hasSavedValues()) return CpuSelection()
        val live = read()
        val owned = load(live)?.takeIf { it.applied == live.values }
        return CpuSelection(live.online.size, owned?.limits.orEmpty())
    }

    @Synchronized
    fun commandPriority(batch: Boolean): String? {
        if (!hasSavedValues()) return null
        val live = read()
        val owned = load(live)?.takeIf { it.applied == live.values } ?: return null
        return when {
            owned.legacy -> CpuWorkload.AFTER_INSTALL.commandPriority
            batch -> CpuWorkload.BATCH.commandPriority
            else -> null
        }
    }

    @Synchronized
    fun select(workload: CpuWorkload, count: Int, publish: (Map<CpuWorkload, CpuLimit>?) -> Boolean): CpuSelection {
        check(RootShell.available())
        val live = read()
        require(count in 0..live.online.size)
        val existing = load(live)
        if (existing != null) {
            check(live.values == existing.applied || live.values == existing.before) {
                "ART CPU properties changed outside the app"
            }
        }
        val owned = existing?.takeIf { it.applied == live.values }
        val baseline = owned?.before ?: live.values
        val limits = owned?.limits.orEmpty() + (workload to count)
        val active = limits.values.any { it > 0 }
        val target = plan(baseline, limits, live.online)
        if (active) save(Owned(live.boot, baseline, target, limits))
        try {
            if (target != live.values) write(live.values, target)
            check(publish(target.takeIf { active })) { "Unable to publish CPU routes" }
            if (!active) save(null)
        } catch (error: Exception) {
            val restored = runCatching {
                if (target != live.values && read().values == target) write(target, live.values)
                read().values == live.values
            }.getOrDefault(false)
            if (restored) save(existing)
            throw error
        }
        return CpuSelection(live.online.size, limits)
    }

    private fun hasSavedValues(): Boolean = saved.contains(SNAPSHOT) || saved.contains("boot")

    private fun read(): Live {
        val output = RootShell.run(buildString {
            appendLine("""printf 'boot=%s\nonline=%s\n' "$(cat /proc/sys/kernel/random/boot_id)" "$(cat /sys/devices/system/cpu/online)" """)
            CpuWorkload.entries.forEach { tier ->
                appendLine("printf '%s=%s\\n' '${tier.threadsProperty}' \"\$(getprop ${tier.threadsProperty})\"")
                appendLine("printf '%s=%s\\n' '${tier.cpuProperty}' \"\$(getprop ${tier.cpuProperty})\"")
            }
        }).requireSuccess()
        val data = output.lineSequence().mapNotNull {
            val parts = it.split('=', limit = 2)
            if (parts.size == 2) parts[0] to parts[1] else null
        }.toMap()
        val boot = data.getValue("boot")
        check(boot.matches(Regex("[0-9a-fA-F-]{36}")))
        val online = cpuIds(data.getValue("online"))
        check(online.isNotEmpty())
        val values = CpuWorkload.entries.associateWith {
            CpuLimit(data.getValue(it.threadsProperty), data.getValue(it.cpuProperty)).also(::validate)
        }
        return Live(boot, values, online)
    }

    private fun write(expected: Map<CpuWorkload, CpuLimit>, target: Map<CpuWorkload, CpuLimit>) {
        fun entries(values: Map<CpuWorkload, CpuLimit>): Map<String, String> = buildMap {
            for ((tier, value) in values) {
                validate(value)
                put(tier.cpuProperty, value.cpus)
                put(tier.threadsProperty, value.threads)
            }
        }
        val from = entries(expected)
        val to = entries(target)
        val changed = from.keys.filter { from[it] != to[it] }
        fun verify(values: Map<String, String>) = values.entries.joinToString(" && ") { (key, value) ->
            "[ \"\$(getprop $key)\" = '$value' ]"
        }
        fun set(key: String, value: String) = "put_prop '$key' '$value'"
        val update = changed.joinToString(" && ") { set(it, to.getValue(it)) }
        val rollback = changed.asReversed().joinToString("\n") { key ->
            "if [ \"\$(getprop $key)\" = '${to.getValue(key)}' ]; then ${set(key, from.getValue(key))}; fi"
        }
        val command = """
            resetprop_bin=$(command -v resetprop)
            if [ -z "${'$'}resetprop_bin" ]; then
              for candidate in /data/adb/ksu/bin/resetprop /data/adb/magisk/resetprop /data/adb/ap/bin/resetprop; do
                if [ -x "${'$'}candidate" ]; then resetprop_bin=${'$'}candidate; break; fi
              done
            fi
            [ -n "${'$'}resetprop_bin" ] || exit 40
            put_prop() {
              if [ -n "${'$'}2" ]; then
                "${'$'}resetprop_bin" -n "${'$'}1" "${'$'}2"
              elif [ -n "$(getprop "${'$'}1")" ]; then
                "${'$'}resetprop_bin" -n --delete "${'$'}1"
              fi
            }
            ${verify(from)} || exit 41
            if $update && ${verify(to)}; then exit 0; fi
            $rollback
            exit 42
        """.trimIndent()
        RootShell.run(command).requireSuccess()
    }

    private fun load(live: Live): Owned? {
        val snapshot = saved.getString(SNAPSHOT, null)
        if (snapshot != null) {
            val json = JSONObject(snapshot)
            if (json.getString("boot") != live.boot) return null
            fun pairs(name: String) = CpuWorkload.entries.associateWith {
                val pair = json.getJSONObject(name).getJSONObject(it.key)
                CpuLimit(pair.getString("threads"), pair.getString("cpus")).also(::validate)
            }
            val caps = CpuWorkload.entries.associateWith { json.getJSONObject("limits").getInt(it.key) }
            return Owned(live.boot, pairs("before"), pairs("applied"), caps)
        }
        if (saved.getString("boot", null) != live.boot) return null
        val tier = CpuWorkload.AFTER_INSTALL
        val before = CpuLimit(saved.getString("before_threads", "").orEmpty(), saved.getString("before_cpus", "").orEmpty())
        val applied = CpuLimit(saved.getString("applied_threads", "").orEmpty(), saved.getString("applied_cpus", "").orEmpty())
        validate(before)
        validate(applied)
        val count = applied.threads.toIntOrNull() ?: return null
        return Owned(live.boot, live.values + (tier to before), live.values + (tier to applied),
            CpuWorkload.entries.associateWith { count }, legacy = true)
    }

    private fun save(owned: Owned?) {
        val editor = saved.edit().clear()
        if (owned != null) {
            if (owned.legacy) {
                val tier = CpuWorkload.AFTER_INSTALL
                editor.putString("boot", owned.boot)
                    .putString("before_threads", owned.before.getValue(tier).threads)
                    .putString("before_cpus", owned.before.getValue(tier).cpus)
                    .putString("applied_threads", owned.applied.getValue(tier).threads)
                    .putString("applied_cpus", owned.applied.getValue(tier).cpus)
            } else {
                fun pairs(values: Map<CpuWorkload, CpuLimit>) = JSONObject().apply {
                    values.forEach { (k, v) -> put(k.key, JSONObject().put("threads", v.threads).put("cpus", v.cpus)) }
                }
                val limits = JSONObject().apply {
                    CpuWorkload.entries.forEach { put(it.key, owned.limits[it] ?: 0) }
                }
                editor.putString(SNAPSHOT, JSONObject().put("boot", owned.boot).put("before", pairs(owned.before))
                    .put("applied", pairs(owned.applied)).put("limits", limits).toString())
            }
        }
        check(editor.commit())
    }

    private fun validate(pair: CpuLimit) {
        check(pair.threads.isEmpty() || pair.threads.toIntOrNull()?.let { it in 1..128 } == true)
        check(pair.cpus.isEmpty() || cpuIds(pair.cpus).isNotEmpty())
    }

    companion object {
        private const val SNAPSHOT = "separate_profiles_snapshot"
        private val cpuSyntax = Regex("\\d{1,3}(?:-\\d{1,3})?")

        fun onlineCoreCount(): Int = runCatching {
            cpuIds(File("/sys/devices/system/cpu/online").readText().trim()).size
        }.getOrDefault(0).takeIf { it > 0 } ?: runCatching {
            Os.sysconf(OsConstants._SC_NPROCESSORS_ONLN).toInt()
        }.getOrDefault(Runtime.getRuntime().availableProcessors()).coerceIn(1, 128)

        fun plan(
            baseline: Map<CpuWorkload, CpuLimit>,
            limits: Map<CpuWorkload, Int>,
            online: List<Int>,
        ): Map<CpuWorkload, CpuLimit> {
            val default = baseline.getValue(CpuWorkload.BATCH)
            val normalLimited = (limits[CpuWorkload.BATCH] ?: 0) > 0
            return CpuWorkload.entries.associateWith { tier ->
                val previous = baseline.getValue(tier)
                val count = limits[tier] ?: 0
                if (count == 0) {
                    if (tier == CpuWorkload.BATCH || !normalLimited) previous else CpuLimit(
                        previous.threads.ifEmpty { default.threads.ifEmpty { online.size.toString() } },
                        previous.cpus.ifEmpty { default.cpus.ifEmpty { online.joinToString(",") } },
                    )
                } else {
                    val preferred = cpuIds(previous.cpus.ifEmpty { default.cpus })
                    val cores = (preferred.filter { it in online } + online).distinct().take(count).sorted()
                    require(cores.size == count)
                    CpuLimit(count.toString(), cores.joinToString(","))
                }
            }
        }

        fun cpuIds(text: String): List<Int> {
            val result = sortedSetOf<Int>()
            for (segment in text.split(',')) {
                if (!cpuSyntax.matches(segment)) return emptyList()
                val ends = segment.split('-').map(String::toInt)
                val first = ends.first()
                val last = ends.last()
                if (first !in 0..127 || last !in first..127) return emptyList()
                result.addAll(first..last)
            }
            return result.toList()
        }
    }
}
