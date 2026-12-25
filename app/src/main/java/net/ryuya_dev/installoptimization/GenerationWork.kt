package net.ryuya_dev.installoptimization

import dev.ryuya.xposedkit.HotReloadGate
import java.util.concurrent.atomic.AtomicInteger

/** 非同期処理もフックと同じ世代の読み取りロックで保護し、退役判定後の開始を防ぐ。 */
internal class GenerationWork(private val gate: HotReloadGate? = null) {
    private val running = AtomicInteger()
    val busy get() = running.get() != 0

    fun <T> run(action: () -> T): T? {
        fun counted(): T {
            running.incrementAndGet()
            try {
                return action()
            } finally {
                running.decrementAndGet()
            }
        }
        val current = gate ?: return counted()
        return current.runOrBypass({ null }) { counted() }
    }
}
