package net.ryuya_dev.installoptimization

import android.os.Handler
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

internal class InstallSettingsWrite private constructor(
    val commit: Method,
    val write: Method,
    val flush: Method,
    private val lock: Field,
    private val handler: Field,
    private val writeMessage: Int,
) {
    fun hasPendingWriteOnCommitThread(service: Any): Boolean {
        val commitLock = lock.get(service) ?: return false
        if (!Thread.holdsLock(commitLock)) return false
        val pmHandler = handler.get(service) as? Handler ?: return false
        return pmHandler.looper.thread === Thread.currentThread() && pmHandler.hasMessages(writeMessage)
    }

    companion object {
        const val KEY = "coalesce_install_settings_writes"

        fun resolve(loader: ClassLoader): InstallSettingsWrite {
            val dex = InstallDexResolvers.resolveSettingsWrite()
            val helper = loader.loadClass(dex?.helperClass ?: "com.android.server.pm.InstallPackageHelper")
            val manager = loader.loadClass(dex?.managerClass ?: "com.android.server.pm.PackageManagerService")
            val commit = helper.getDeclaredMethod("commitPackagesLocked", List::class.java, IntArray::class.java)
            val write = manager.getDeclaredMethod("writeSettingsLPrTEMP", Boolean::class.javaPrimitiveType)
            val flush = manager.getDeclaredMethod("writeSettings", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            val lock = manager.getDeclaredField("mLock").apply { isAccessible = true }
            val handler = manager.getDeclaredField("mHandler").apply { isAccessible = true }
            check(listOf(commit, write, flush).all {
                it.returnType == Void.TYPE && !Modifier.isStatic(it.modifiers)
            })
            check(!Modifier.isStatic(lock.modifiers) && !lock.type.isPrimitive)
            check(!Modifier.isStatic(handler.modifiers) && Handler::class.java.isAssignableFrom(handler.type))
            val message = try {
                manager.getDeclaredField("WRITE_SETTINGS")
            } catch (_: NoSuchFieldException) {
                null
            }
            val writeMessage = if (message != null) {
                check(Modifier.isStatic(message.modifiers) && message.type == Int::class.javaPrimitiveType)
                message.apply { isAccessible = true }.getInt(null)
            } else {
                // The optimizer inlines the settings message constant on the reviewed builds.
                check(InstallerFramework.supports(InstallerFramework.Feature.SETTINGS_WRITE))
                13
            }
            check(writeMessage > 0)
            return InstallSettingsWrite(commit, write, flush, lock, handler, writeMessage)
        }
    }
}
