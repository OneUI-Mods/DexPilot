package net.ryuya_dev.installoptimization

import java.io.BufferedReader
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

internal object RootShell {
    private const val MAX_OUTPUT = 12 * 1024 * 1024
    private val packagePattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)*")

    data class Result(val code: Int, val output: String) {
        fun requireSuccess(): String {
            check(code == 0) { "Root command failed with exit code $code" }
            return output
        }
    }

    fun available(): Boolean =
        runCatching { run("exec id -u", 45).requireSuccess().trim() == "0" }.getOrDefault(false)

    fun compile(packageName: String, commandPriority: String?): CompileResult {
        require(packagePattern.matches(packageName))
        require(commandPriority == null || CpuWorkload.entries.any { it.commandPriority == commandPriority })
        val priority = commandPriority?.let { " -p $it" }.orEmpty()
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val result = run("exec cmd package compile -m speed --primary-dex -v$priority $packageName", 900)
        return if (result.code == 0) ArtStatusParser.compileResult(result.output) else CompileResult.FAILED
    }

    fun run(command: String, timeoutSeconds: Long = 25): Result {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        return await(process, timeoutSeconds)
    }

    fun artStatus(): Map<String, DexStatus> {
        val process = ProcessBuilder("su", "-c", "exec pm art dump").redirectErrorStream(true).start()
        return readOutput(process, 90) { reader -> ArtStatusParser.parse(reader.lineSequence()) }
            .also { check(process.exitValue() == 0 && it.isNotEmpty()) }
    }

    internal fun await(process: Process, timeoutSeconds: Long): Result {
        val output = readOutput(process, timeoutSeconds) { reader ->
            val text = StringBuilder()
            val buffer = CharArray(8192)
            var truncated = false
            while (true) {
                val count = reader.read(buffer)
                if (count == -1) break
                if (text.length + count <= MAX_OUTPUT) text.append(buffer, 0, count)
                else truncated = true
            }
            check(!truncated) { "Root command produced excessive output" }
            text.toString()
        }
        return Result(process.exitValue(), output)
    }

    private fun <T> readOutput(process: Process, timeoutSeconds: Long, read: (BufferedReader) -> T): T {
        val output = FutureTask { process.inputStream.bufferedReader().use(read) }
        val reader = Thread(output, "InstallOptimization-output").apply {
            isDaemon = true
            start()
        }
        try {
            process.outputStream.close()
            check(process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) { "Root command timed out" }
            return output.get(5, TimeUnit.SECONDS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        } finally {
            val interrupted = Thread.interrupted()
            try {
                if (process.isAlive) {
                    process.destroy()
                    if (!process.waitFor(350, TimeUnit.MILLISECONDS)) {
                        process.destroyForcibly()
                        process.waitFor(2, TimeUnit.SECONDS)
                    }
                }
                if (!output.isDone) {
                    runCatching { process.inputStream.close() }.getOrDefault(Unit)
                    output.cancel(true)
                }
                reader.join(1000)
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
        }
    }
}
