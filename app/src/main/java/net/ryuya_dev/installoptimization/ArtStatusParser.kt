package net.ryuya_dev.installoptimization

internal enum class DexStatus { FULL, PROFILE, PARTIAL, UNCOMPILED, NO_DEX, UNKNOWN }

internal enum class CompileResult { COMPILED, VERIFIED_ONLY, UNCHANGED, FAILED }

internal object ArtStatusParser {
    private val packageHeader = Regex("^\\[([A-Za-z0-9_.]+)]$")
    private val filter = Regex("\\[status=([a-z0-9-]+)]")
    private val full = setOf("speed", "everything", "space", "balanced", "time")
    private val profile = setOf("speed-profile", "everything-profile", "space-profile")
    private val verifiedOnly = setOf(
        "verify", "extract", "assume-verified", "quicken", "skip",
        "run-from-apk", "run-from-vdex", "run-from-apk-fallback",
    )

    fun parse(dump: String): Map<String, DexStatus> = parse(dump.lineSequence())

    fun parse(lines: Sequence<String>): Map<String, DexStatus> {
        val statuses = linkedMapOf<String, DexStatus?>()
        var current: String? = null
        var combined: DexStatus? = null
        for (line in lines) {
            val name = packageHeader.matchEntire(line.trimEnd())?.groupValues?.get(1)
            if (name != null) {
                current = name
                combined = statuses.putIfAbsent(name, null)
                continue
            }
            val packageName = current ?: continue
            if (line.trimStart().startsWith("known secondary dex files", ignoreCase = true)) {
                current = null
                continue
            }
            if ("[primary-abi]" !in line) continue
            val actual = filter.find(line)?.groupValues?.get(1) ?: continue
            val status = when (actual) {
                in full -> DexStatus.FULL
                in profile -> DexStatus.PROFILE
                in verifiedOnly -> DexStatus.UNCOMPILED
                else -> DexStatus.UNKNOWN
            }
            combined = combine(combined, status)
            statuses[packageName] = combined
        }
        return statuses.mapValues { it.value ?: DexStatus.UNKNOWN }
    }

    /** 各分割 APK の判定をその場で統合し、元の行やフィルター一覧は保持しない。 */
    private fun combine(previous: DexStatus?, next: DexStatus): DexStatus = when {
        previous == null || previous == next -> next
        previous == DexStatus.PARTIAL -> DexStatus.PARTIAL
        (previous == DexStatus.FULL && next == DexStatus.PROFILE) ||
            (previous == DexStatus.PROFILE && next == DexStatus.FULL) -> DexStatus.PROFILE
        previous == DexStatus.FULL || previous == DexStatus.PROFILE ||
            next == DexStatus.FULL || next == DexStatus.PROFILE -> DexStatus.PARTIAL
        else -> DexStatus.UNKNOWN
    }

    private val actualFilter = Regex("actualCompilerFilter=([a-z0-9-]+)(?=[,}\\s])")
    private val performed = Regex("(?:^|[,\\s])status=PERFORMED(?=[,}\\s])")

    fun compileResult(output: String): CompileResult {
        val finalStatus = output.lineSequence().lastOrNull { it.trimStart().startsWith("Final Status:") }
            ?.substringAfter(':')?.trim()
        return when (finalStatus) {
            "SKIPPED", "PERFORMED" -> {
                var verified = false
                for (line in output.lineSequence()) {
                    val actual = actualFilter.find(line)?.groupValues?.get(1) ?: continue
                    if (finalStatus == "PERFORMED" && performed.containsMatchIn(line) &&
                        (actual in full || actual in profile)
                    ) return CompileResult.COMPILED
                    if (actual in verifiedOnly) verified = true
                }
                if (verified) CompileResult.VERIFIED_ONLY else CompileResult.UNCHANGED
            }
            else -> CompileResult.FAILED
        }
    }
}
