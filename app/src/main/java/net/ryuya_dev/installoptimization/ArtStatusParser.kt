package net.ryuya_dev.installoptimization

internal enum class DexStatus { FULL, PROFILE, PARTIAL, UNCOMPILED, NO_DEX, UNKNOWN }

internal enum class CompileResult { COMPILED, UNCHANGED, FAILED }

internal object ArtStatusParser {
    private val packageHeader = Regex("^\\[([A-Za-z0-9_.]+)]$")
    private val filter = Regex("\\[status=([a-z0-9-]+)]")
    private val full = setOf("speed", "everything", "space", "balanced", "time")
    private val profile = setOf("speed-profile", "everything-profile", "space-profile")
    private val verifiedOnly = setOf(
        "verify", "extract", "assume-verified", "quicken", "skip",
        "run-from-apk", "run-from-vdex", "run-from-apk-fallback",
    )

    fun parse(dump: String): Map<String, DexStatus> {
        val entries = linkedMapOf<String, MutableList<String>>()
        var current: MutableList<String>? = null
        var inPrimary = false
        for (line in dump.lineSequence()) {
            val name = packageHeader.matchEntire(line.trimEnd())?.groupValues?.get(1)
            if (name != null) {
                current = entries.getOrPut(name) { mutableListOf() }
                inPrimary = true
                continue
            }
            if (line.trimStart().startsWith("known secondary dex files", ignoreCase = true)) {
                inPrimary = false
            }
            if (inPrimary && "[primary-abi]" in line) {
                filter.find(line)?.groupValues?.get(1)?.let { current?.add(it) }
            }
        }
        return entries.mapValues { (_, filters) -> summarize(filters) }
    }

    private val actualFilter = Regex("actualCompilerFilter=([a-z0-9-]+)(?=[,}\\s])")
    private val performed = Regex("(?:^|[,\\s])status=PERFORMED(?=[,}\\s])")

    fun compileResult(output: String): CompileResult {
        val finalStatus = output.lineSequence().lastOrNull { it.trimStart().startsWith("Final Status:") }
            ?.substringAfter(':')?.trim()
        return when (finalStatus) {
            "SKIPPED" -> CompileResult.UNCHANGED
            "PERFORMED" -> if (output.lineSequence().any { line ->
                    performed.containsMatchIn(line) &&
                        actualFilter.find(line)?.groupValues?.get(1)?.let { it in full || it in profile } == true
                }) CompileResult.COMPILED else CompileResult.UNCHANGED
            else -> CompileResult.FAILED
        }
    }

    private fun summarize(filters: List<String>): DexStatus = when {
        filters.isEmpty() -> DexStatus.UNKNOWN
        filters.all { it in full } -> DexStatus.FULL
        filters.all { it in full || it in profile } -> DexStatus.PROFILE
        filters.any { it in full || it in profile } -> DexStatus.PARTIAL
        filters.all { it in verifiedOnly } -> DexStatus.UNCOMPILED
        else -> DexStatus.UNKNOWN
    }
}
