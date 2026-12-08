package net.ryuya_dev.installoptimization

import android.content.SharedPreferences
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** ユニットテスト用のインメモリ SharedPreferences 実装。commit と apply の呼び出し回数を記録する。 */
internal class InMemorySharedPreferences : SharedPreferences {
    private val values = ConcurrentHashMap<String, Any>()
    val commitCount = AtomicInteger(0)
    val applyCount = AtomicInteger(0)

    override fun getAll(): MutableMap<String, *> = HashMap(values)

    override fun getString(key: String?, defValue: String?): String? =
        (key?.let { values[it] } as? String) ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        (key?.let { values[it] } as? Set<String>)?.toMutableSet() ?: defValues

    override fun getInt(key: String?, defValue: Int): Int =
        (key?.let { values[it] } as? Int) ?: defValue

    override fun getLong(key: String?, defValue: Long): Long =
        (key?.let { values[it] } as? Long) ?: defValue

    override fun getFloat(key: String?, defValue: Float): Float =
        (key?.let { values[it] } as? Float) ?: defValue

    override fun getBoolean(key: String?, defValue: Boolean): Boolean =
        (key?.let { values[it] } as? Boolean) ?: defValue

    override fun contains(key: String?): Boolean = key != null && values.containsKey(key)

    override fun edit(): SharedPreferences.Editor = EditorImpl()

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    private inner class EditorImpl : SharedPreferences.Editor {
        private val staged = LinkedHashMap<String, Any?>()
        private var clearRequested = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putStringSet(
            key: String?,
            values: MutableSet<String>?,
        ): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = values?.toSet()
        }

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun remove(key: String?): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = null
        }

        override fun clear(): SharedPreferences.Editor = apply { clearRequested = true }

        private fun flush() {
            if (clearRequested) values.clear()
            for ((k, v) in staged) {
                if (v == null) values.remove(k) else values[k] = v
            }
        }

        override fun commit(): Boolean {
            flush()
            commitCount.incrementAndGet()
            return true
        }

        override fun apply() {
            flush()
            applyCount.incrementAndGet()
        }
    }
}
