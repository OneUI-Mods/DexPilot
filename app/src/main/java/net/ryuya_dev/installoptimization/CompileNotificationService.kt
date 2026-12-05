package net.ryuya_dev.installoptimization

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder

/** Keeps a user-started ART compilation alive and reports completed packages. */
internal class CompileNotificationService : Service() {
    private var total = 1
    private var done = 0
    private var label = ""
    private var batch = false
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> {
                total = intent.getIntExtra(TOTAL, 1).coerceAtLeast(1)
                batch = intent.getBooleanExtra(BATCH, false)
                done = 0
                label = intent.getStringExtra(LABEL).orEmpty()
                stopping = false
                channel()
                startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            }
            UPDATE -> {
                total = intent.getIntExtra(TOTAL, total).coerceAtLeast(1)
                done = intent.getIntExtra(DONE, done).coerceIn(0, total)
                label = intent.getStringExtra(LABEL).orEmpty()
                runCatching { manager.notify(ID, notification()) }
            }
            STOP -> {
                stopping = true
                (application as InstallOptimizationApplication).dexopt.stopAfterCurrent()
                runCatching { manager.notify(ID, notification()) }
            }
            FINISH -> {
                val summary = CompileSummary(
                    intent.getIntExtra(COMPILED, 0),
                    intent.getIntExtra(UNCHANGED, 0),
                    intent.getIntExtra(FAILED, 0),
                    intent.getBooleanExtra(CANCELLED, false),
                )
                stopForeground(STOP_FOREGROUND_REMOVE)
                runCatching { manager.notify(ID, completion(summary)) }
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private val manager get() = getSystemService(NotificationManager::class.java)

    private fun channel() {
        manager.createNotificationChannel(NotificationChannel(
            CHANNEL,
            getString(R.string.notification_channel_compile),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_compile_description)
        })
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun notification(): Notification {
        val title = if (batch) getString(R.string.notification_compile_title_batch)
            else getString(R.string.notification_compile_title_single, label)
        val body = when {
            stopping -> getString(R.string.notification_compile_stopping, label)
            label.isEmpty() -> getString(R.string.notification_compile_preparing)
            else -> getString(R.string.notification_compile_progress, done, total, label)
        }
        val stop = PendingIntent.getService(
            this, 1, Intent(this, javaClass).setAction(STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_compile)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(openApp())
            .setProgress(total, done, !batch)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null,
                getString(R.string.notification_action_stop), stop).build())
            .build()
    }

    private fun completion(summary: CompileSummary): Notification {
        val title = when {
            summary.cancelled -> getString(R.string.notification_compile_stopped)
            summary.failed > 0 -> if (batch) getString(R.string.notification_compile_failed_batch)
                else getString(R.string.notification_compile_failed_single, label)
            batch -> getString(R.string.notification_compile_done_batch)
            summary.compiled > 0 -> getString(R.string.notification_compile_done_single, label)
            else -> getString(R.string.notification_compile_unchanged_single, label)
        }
        val body = if (batch) getString(
            if (summary.cancelled) R.string.compile_stopped else R.string.compile_finished,
            summary.compiled, summary.unchanged, summary.failed,
        ) else if (summary.failed > 0) getString(R.string.notification_compile_failed_detail) else ""
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_compile)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(openApp())
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "manual_compile"
        private const val ID = 3201
        private const val START = "net.ryuya_dev.installoptimization.COMPILE_START"
        private const val UPDATE = "net.ryuya_dev.installoptimization.COMPILE_UPDATE"
        private const val STOP = "net.ryuya_dev.installoptimization.COMPILE_STOP"
        private const val FINISH = "net.ryuya_dev.installoptimization.COMPILE_FINISH"
        private const val TOTAL = "total"
        private const val DONE = "done"
        private const val LABEL = "label"
        private const val BATCH = "batch"
        private const val COMPILED = "compiled"
        private const val UNCHANGED = "unchanged"
        private const val FAILED = "failed"
        private const val CANCELLED = "cancelled"

        fun begin(context: Context, total: Int, label: String, batch: Boolean) {
            context.startForegroundService(Intent(context, CompileNotificationService::class.java)
                .setAction(START).putExtra(TOTAL, total).putExtra(LABEL, label)
                .putExtra(BATCH, batch))
        }

        fun update(context: Context, total: Int, done: Int, label: String) {
            context.startService(Intent(context, CompileNotificationService::class.java)
                .setAction(UPDATE).putExtra(TOTAL, total).putExtra(DONE, done)
                .putExtra(LABEL, label))
        }

        fun finish(context: Context, summary: CompileSummary) {
            context.startService(Intent(context, CompileNotificationService::class.java)
                .setAction(FINISH).putExtra(COMPILED, summary.compiled)
                .putExtra(UNCHANGED, summary.unchanged).putExtra(FAILED, summary.failed)
                .putExtra(CANCELLED, summary.cancelled))
        }
    }
}
