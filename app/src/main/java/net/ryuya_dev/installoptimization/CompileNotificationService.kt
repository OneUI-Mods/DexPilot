package net.ryuya_dev.installoptimization

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log

/** 手動コンパイルの進捗を通知し、起動に成功したサービスだけが処理を開始する。 */
internal class CompileNotificationService : Service() {
    private val controller get() = (application as InstallOptimizationApplication).dexopt
    private var active: CompileRun? = null
    private var total = 1
    private var done = 0
    private var label = ""
    private var batch = false
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> {
                val request = controller.pendingRun
                if (request == null || request.timedOut) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                total = request.targets.size
                batch = request.batch
                done = 0
                label = request.targets.first().label
                stopping = false
                runCatching {
                    channel()
                    startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                    active = request
                    runCatching { manager.cancel(RESULT_ID) }.onFailure { Log.w(TAG, "古い通知を消去できません", it) }
                    controller.started(request, this)
                }.onFailure {
                    Log.w(TAG, "コンパイル用のサービスを開始できません", it)
                    active = null
                    stopNow(startId)
                    controller.startFailed(request)
                }
            }
            STOP -> {
                if (active == null) stopSelf(startId) else {
                    stopping = true
                    controller.stopAfterCurrent()
                    runCatching { postNotification(ID, notification()) }.onFailure { Log.w(TAG, "停止通知を更新できません", it) }
                }
            }
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        val request = active
        active = null
        val remaining = try {
            request?.timeout().orEmpty()
        } finally {
            stopNow(startId)
        }
        if (request == null) return
        controller.timedOut(request, remaining)
        runCatching {
            postNotification(RESULT_ID, Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_compile)
                .setContentTitle(getString(R.string.compile_timeout))
                .setContentText(if (remaining.isEmpty()) null else getString(R.string.compile_remaining, remaining.size))
                .setContentIntent(openApp())
                .setAutoCancel(true)
                .build())
        }.onFailure { Log.w(TAG, "時間切れの通知を表示できません", it) }
    }

    private fun postNotification(id: Int, notification: Notification) {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            manager.notify(id, notification)
        }
    }

    private fun stopNow(startId: Int) {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            .onFailure { Log.w(TAG, "フォアグラウンド状態の解除に失敗しました", it) }
        runCatching { stopSelf(startId) }.onFailure { stopServiceFallback(this) }
    }

    fun update(request: CompileRun, progress: CompileProgress) {
        if (active !== request || request.timedOut) return
        done = progress.done
        label = progress.label
        postNotification(ID, notification())
    }

    fun finish(request: CompileRun, summary: CompileSummary) {
        if (active !== request || request.timedOut) return
        active = null
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
            postNotification(RESULT_ID, completion(summary))
        } finally {
            stopSelf()
        }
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
        this, ID, Intent(this, MainActivity::class.java).putExtra(SHOW_APPS, true),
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
                else getString(R.string.notification_compile_failed_single)
            batch -> getString(R.string.notification_compile_done_batch)
            summary.compiled > 0 -> getString(R.string.notification_compile_done_single)
            summary.verified > 0 -> getString(R.string.notification_compile_verified_single)
            else -> getString(R.string.notification_compile_unchanged_single)
        }
        val body = if (batch) getString(
            if (summary.cancelled) R.string.compile_stopped else R.string.compile_finished,
            summary.compiled, summary.unchanged, summary.failed, summary.verified,
        ) else label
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
        private const val STOP = "net.ryuya_dev.installoptimization.COMPILE_STOP"
        private const val RESULT_ID = 3203
        const val SHOW_APPS = "show_apps"

        fun begin(context: Context): Boolean = runCatching {
            context.startForegroundService(Intent(context, CompileNotificationService::class.java)
                .setAction(START)) != null
        }.onFailure { Log.w(TAG, "サービス起動要求に失敗しました", it) }.getOrDefault(false)

        fun reportStartFailure(context: Context) {
            runCatching {
                if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED) return
                val manager = context.getSystemService(NotificationManager::class.java)
                manager.createNotificationChannel(NotificationChannel(CHANNEL,
                    context.getString(R.string.notification_channel_compile), NotificationManager.IMPORTANCE_LOW))
                manager.notify(RESULT_ID, Notification.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_compile)
                    .setContentTitle(context.getString(R.string.compile_start_failed))
                    .setAutoCancel(true)
                    .build())
            }.onFailure { Log.w(TAG, "起動失敗の通知を表示できません", it) }
        }

        fun stopServiceFallback(context: Context) {
            runCatching { context.stopService(Intent(context, CompileNotificationService::class.java)) }
                .onFailure { Log.w(TAG, "サービスの停止に失敗しました", it) }
        }
    }
}
