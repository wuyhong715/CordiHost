package io.github.cordihost.host

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import io.github.cordihost.MainActivity
import io.github.cordihost.R

open class HostApplication : Application() {
    open val controller by lazy { HostController(this) }
}

/** Keep a user-started session alive when switching apps. Never restart it at boot. */
class SessionService : Service() {
    private val controller get() = (application as HostApplication).controller

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            controller.stop()
            if (!controller.state.value.busy) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val channel = NotificationChannel(CHANNEL, "运行中的环境", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, SessionService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("CordiHost 会话")
            .setContentText("点按返回工作区")
            .setContentIntent(open)
            .setOngoing(true)
            .setSmallIcon(R.drawable.ic_notification)
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .build()
        startForeground(73, notification)
        val run = intent?.getLongExtra(RUN_ID, -1L) ?: -1L
        if (!controller.serviceReady(run)) stopSelfResult(startId)
        return START_NOT_STICKY
    }

    companion object {
        internal const val CHANNEL = "active_session"
        internal const val RUN_ID = "io.github.cordihost.RUN_ID"
        private const val STOP = "io.github.cordihost.STOP"
    }
}
