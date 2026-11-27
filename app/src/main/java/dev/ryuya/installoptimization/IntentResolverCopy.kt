package dev.ryuya.installoptimization

import android.os.Build
import android.util.ArrayMap
import java.lang.reflect.Method

internal class IntentResolverCopy private constructor(
    val target: Method,
    private val resolvers: Set<Class<*>>,
) {
    @Suppress("UNCHECKED_CAST")
    fun copy(resolver: Any?, destination: Any?, source: Any?): Boolean {
        if (resolver == null || resolver.javaClass !in resolvers || destination === source ||
            destination?.javaClass != ArrayMap::class.java || source?.javaClass != ArrayMap::class.java
        ) return false
        val output = destination as ArrayMap<String, Array<Any?>>
        val input = source as ArrayMap<String, Array<Any?>>

        // These resolvers use the base snapshot method, which returns each element unchanged.
        // Keep a separate array for every bucket, just as the platform does.
        output.clear()
        output.putAll(input)
        for (index in 0 until output.size) {
            output.setValueAt(index, output.valueAt(index).clone())
        }
        return true
    }

    companion object {
        fun resolve(loader: ClassLoader): IntentResolverCopy {
            check(Build.MODEL == "SM-S948Q" && Build.VERSION.INCREMENTAL == "S948QOPU1BZI9")
            val base = loader.loadClass("com.android.server.IntentResolver")
            val target = base.getDeclaredMethod("copyInto", ArrayMap::class.java, ArrayMap::class.java)
            val resolvers = listOf("ActivityIntentResolver", "ReceiverIntentResolver", "ServiceIntentResolver")
                .map { loader.loadClass("com.android.server.pm.resolution.ComponentResolver\$" + it) }
                .toSet()
            check(target.returnType == Void.TYPE)
            check(resolvers.all { it.getMethod("snapshot", Any::class.java).declaringClass == base })
            return IntentResolverCopy(target, resolvers)
        }
    }
}
