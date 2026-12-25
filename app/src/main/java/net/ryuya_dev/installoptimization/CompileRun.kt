package net.ryuya_dev.installoptimization

/** タイムアウトは実行中のコマンドも中断し、手動停止はその完了を待つ。 */
internal class CompileRun(val targets: List<InstalledApp>, val batch: Boolean) {
    @Volatile var timedOut = false
        private set
    @Volatile var stopAfterCurrent = false
    private var worker: Thread? = null
    private var completed = 0

    @Synchronized
    fun timeout(): List<String> {
        timedOut = true
        worker?.interrupt()
        return targets.drop(completed).map { it.packageName }
    }

    fun execute(
        priority: () -> String?,
        compile: (String, String?) -> CompileResult,
        update: (CompileProgress) -> Unit,
        finish: (CompileSummary) -> Unit,
        stopService: () -> Unit,
    ): CompileSummary {
        var compiled = 0
        var verified = 0
        var unchanged = 0
        var failed = 0
        fun summary() = CompileSummary(compiled, unchanged, failed, completed < targets.size, verified)
        try {
            synchronized(this) {
                if (timedOut) return summary()
                worker = Thread.currentThread()
            }
            val commandPriority = runCatching(priority).getOrNull()
            for (app in targets) {
                if (stopAfterCurrent || timedOut) break
                runCatching { update(CompileProgress(targets.size, completed, app.label)) }.getOrDefault(Unit)
                if (stopAfterCurrent || timedOut) break
                val result = runCatching { compile(app.packageName, commandPriority) }
                    .getOrDefault(CompileResult.FAILED)
                synchronized(this) {
                    // 中断中だったアプリの結果は未確定なので、再開対象に含める。
                    if (!timedOut) {
                        when (result) {
                            CompileResult.COMPILED -> compiled++
                            CompileResult.VERIFIED_ONLY -> verified++
                            CompileResult.UNCHANGED -> unchanged++
                            CompileResult.FAILED -> failed++
                        }
                        completed++
                    }
                }
            }
            return summary()
        } finally {
            synchronized(this) {
                worker = null
                if (timedOut) Thread.interrupted()
            }
            runCatching { finish(summary()) }.onFailure { stopService() }
        }
    }
}
