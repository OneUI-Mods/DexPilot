package net.ryuya_dev.installoptimization

import android.util.ArrayMap
import android.util.ArraySet
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.lang.reflect.Method

internal class IntentResolverCopy private constructor(
    val target: Method,
    val copyFrom: Method,
    private val filters: Field,
    private val indexes: List<Field>,
    private val resolvers: Set<Class<*>>,
) {
    @Suppress("UNCHECKED_CAST")
    fun copy(resolver: Any?, destination: Any?, source: Any?): Boolean {
        if (resolver == null || resolver.javaClass !in resolvers || destination === source ||
            destination?.javaClass != ArrayMap::class.java || source?.javaClass != ArrayMap::class.java
        ) return false
        val output = destination as ArrayMap<String, Array<Any?>>
        val input = source as ArrayMap<String, Array<Any?>>

        copyIndex(output, input)
        return true
    }

    private fun copyIndex(output: ArrayMap<String, Array<Any?>>, input: ArrayMap<String, Array<Any?>>) {
        // These resolvers use the base snapshot method, which returns each element unchanged.
        // Keep a separate array for every bucket, just as the platform does.
        output.clear()
        output.putAll(input)
        for (index in 0 until output.size) {
            output.setValueAt(index, output.valueAt(index).clone())
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun copyAll(destination: Any?, source: Any?): Boolean {
        if (destination == null || destination.javaClass !in resolvers || source === destination ||
            source?.javaClass != destination.javaClass
        ) return false
        val destinationFilters = filters.get(destination) as ArraySet<Any?>
        val sourceFilters = filters.get(source) as ArraySet<Any?>
        // Pair entries keep the same identity and hash, as with the base snapshot method.
        destinationFilters.clear()
        destinationFilters.addAll(sourceFilters)
        for (index in indexes) {
            copyIndex(
                index.get(destination) as ArrayMap<String, Array<Any?>>,
                index.get(source) as ArrayMap<String, Array<Any?>>,
            )
        }
        return true
    }

    companion object {
        fun resolve(loader: ClassLoader): IntentResolverCopy {
            check(InstallerFramework.supports(InstallerFramework.Feature.SETTINGS_WRITE))
            val dex = InstallDexResolvers.resolveIntentResolverCopy()
            val base = loader.loadClass(dex?.baseClass ?: "com.android.server.IntentResolver")
            val target = base.getDeclaredMethod("copyInto", ArrayMap::class.java, ArrayMap::class.java)
            val resolvers = listOf("ActivityIntentResolver", "ReceiverIntentResolver", "ServiceIntentResolver")
                .map { loader.loadClass("com.android.server.pm.resolution.ComponentResolver\$" + it) }
                .toSet()
            check(target.returnType == Void.TYPE && !Modifier.isStatic(target.modifiers))
            check(resolvers.all { it.getMethod("snapshot", Any::class.java).declaringClass == base })
            val copyFrom = base.getDeclaredMethod("copyFrom", base)
            check(copyFrom.returnType == Void.TYPE && !Modifier.isStatic(copyFrom.modifiers))
            val filters = base.getDeclaredField("mFilters").apply { isAccessible = true }
            val indexes = listOf("mTypeToFilter", "mBaseTypeToFilter", "mWildTypeToFilter",
                "mSchemeToFilter", "mActionToFilter", "mTypedActionToFilter")
                .map { name -> base.getDeclaredField(name).apply { isAccessible = true } }
            check(filters.type == ArraySet::class.java && Modifier.isFinal(filters.modifiers) && !Modifier.isStatic(filters.modifiers))
            check(indexes.all {
                it.type == ArrayMap::class.java && Modifier.isFinal(it.modifiers) && !Modifier.isStatic(it.modifiers)
            })
            return IntentResolverCopy(target, copyFrom, filters, indexes, resolvers)
        }
    }
}
