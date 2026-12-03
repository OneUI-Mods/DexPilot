package net.ryuya_dev.installoptimization

import android.content.SharedPreferences

internal enum class InstallMode(val key: String) {
    STOCK("stock"),
    FAST("fast"),
    NO_PRECOMPILE("no_precompile"),
    COMPILE_AFTER("compile_after");

    fun filter(explicit: String?, reason: String, stock: String): String? {
        if (explicit != null || (reason != "install" && !reason.startsWith("install-"))) return null
        return when (this) {
            STOCK -> null
            FAST -> if (reason in ordinary && stock in fastInstallFilters) "skip" else null
            NO_PRECOMPILE, COMPILE_AFTER -> "skip"
        }
    }

    companion object {
        const val GROUP = "install_optimization"
        const val SELECTION = "install_mode"
        const val LEGACY_FAST = "prefer_fast_install"
        const val CPU_THREADS = "limited_dexopt_threads"
        const val CPU_SET = "limited_dexopt_cpu_set"
        private val fastInstallFilters = setOf("verify", "speed-profile")
        private val ordinary = setOf("install", "install-bulk", "install-bulk-secondary")

        fun fromStored(key: String?, legacyFast: Boolean): InstallMode =
            if (key == null) {
                if (legacyFast) FAST else STOCK
            } else {
                entries.firstOrNull { it.key == key } ?: STOCK
            }

        fun read(settings: SharedPreferences?): InstallMode = runCatching {
            fromStored(settings?.getString(SELECTION, null), settings?.getBoolean(LEGACY_FAST, false) == true)
        }.getOrDefault(STOCK)
    }
}
