package net.ryuya_dev.installoptimization

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

/** Displays an indeterminate progress bar while system_server compiles an installed app. */
class DeferredCompileReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val packageName = intent.getStringExtra(PACKAGE) ?: return
        if (!PACKAGE_NAME.matches(packageName)) return
        val manager = context.getSystemService(NotificationManager::class.java)
        val id = packageName.hashCode() and Int.MAX_VALUE
        if (!intent.getBooleanExtra(ACTIVE, false)) {
            manager.cancel(id)
            return
        }
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) return
        manager.createNotificationChannel(NotificationChannel(
            CHANNEL, context.getString(R.string.notification_channel_auto_compile),
            NotificationManager.IMPORTANCE_LOW,
        ))
        val label = runCatching {
            context.packageManager.getApplicationLabel(
                context.packageManager.getApplicationInfo(packageName, 0)).toString()
        }.getOrDefault(packageName)
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_compile)
            .setContentTitle(context.getString(R.string.notification_compile_title_single, label))
            .setContentText(context.getString(R.string.notification_auto_compile_body))
            .setContentIntent(open)
            .setProgress(0, 0, true)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
        runCatching { manager.notify(id, notification) }
    }

    companion object {
        const val ACTION = "net.ryuya_dev.installoptimization.DEFERRED_COMPILE"
        const val PACKAGE = "package"
        const val ACTIVE = "active"
        private const val CHANNEL = "auto_compile"
        private val PACKAGE_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+")
    }
}
