package dev.ryuya.installoptimization

import android.os.Build
import android.os.Handler
import java.lang.reflect.Field
import java.lang.reflect.Method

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
            val helper = loader.loadClass("com.android.server.pm.InstallPackageHelper")
            val manager = loader.loadClass("com.android.server.pm.PackageManagerService")
            val commit = helper.getDeclaredMethod("commitPackagesLocked", List::class.java, IntArray::class.java)
            val write = manager.getDeclaredMethod("writeSettingsLPrTEMP", Boolean::class.javaPrimitiveType)
            val flush = manager.getDeclaredMethod("writeSettings", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            val lock = manager.getDeclaredField("mLock").apply { isAccessible = true }
            val handler = manager.getDeclaredField("mHandler").apply { isAccessible = true }
            check(listOf(commit, write, flush).all { it.returnType == Void.TYPE })
            check(Handler::class.java.isAssignableFrom(handler.type))
            val writeMessage = runCatching {
                manager.getDeclaredField("WRITE_SETTINGS").apply { isAccessible = true }.getInt(null)
            }.getOrElse {
                // On this Samsung firmware the optimizer inlines the message constant.
                check(Build.MODEL == "SM-S948Q" && Build.VERSION.INCREMENTAL == "S948QOPU1BZI9")
                13
            }
            check(writeMessage > 0)
            return InstallSettingsWrite(commit, write, flush, lock, handler, writeMessage)
        }
    }
}
