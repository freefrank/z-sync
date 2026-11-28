package com.z63.sync.sync

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.z63.sync.App
import com.z63.sync.R
import com.z63.sync.ui.MainActivity

object Notifier {
    const val ID_SERVICE = 1
    private const val ID_ALERT = 2

    private fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(
        ctx, 0,
        Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun stopAction(ctx: Context): Notification.Action {
        val pi = PendingIntent.getService(
            ctx, 1,
            Intent(ctx, SyncService::class.java).setAction(SyncService.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(null, "停止", pi).build()
    }

    fun service(ctx: Context, s: SyncState): Notification {
        val b = Notification.Builder(ctx, App.CH_SERVICE)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentIntent(openApp(ctx))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .addAction(stopAction(ctx))
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        val title = s.camera?.let { "Z Sync · $it" } ?: "Z Sync"
        b.setContentTitle(title)
        if (s.phase == Phase.TRANSFERRING && s.active.isNotEmpty()) {
            val a = s.active.first()
            val pct = if (a.size > 0) (a.done * 100 / a.size).toInt() else 0
            b.setContentText("${a.name} · 剩余 ${s.queued} · ${fmtSpeed(s.speed)}")
            b.setProgress(100, pct, false)
            b.setSubText("已完成 ${s.done}")
        } else {
            b.setContentText(s.message)
            if (s.done > 0) b.setSubText("已完成 ${s.done}")
        }
        return b.build()
    }

    fun update(ctx: Context, s: SyncState) {
        ctx.getSystemService(NotificationManager::class.java).notify(ID_SERVICE, service(ctx, s))
    }

    fun pairing(ctx: Context, code: String) {
        val n = Notification.Builder(ctx, App.CH_ALERT)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("相机请求配对")
            .setContentText("核对相机屏幕上的验证码：$code，打开 App 确认")
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(ID_ALERT, n)
    }

    fun cancelAlert(ctx: Context) {
        ctx.getSystemService(NotificationManager::class.java).cancel(ID_ALERT)
    }

    fun fmtSpeed(bps: Long): String = when {
        bps >= 1 shl 20 -> "%.1f MB/s".format(bps / 1048576.0)
        bps >= 1024 -> "%d KB/s".format(bps / 1024)
        else -> "$bps B/s"
    }
}
