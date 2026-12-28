package io.github.cordihost.host

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.cordihost.MainActivity
import io.github.cordihost.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

private class SessionCpuLock(private val power: PowerManager) : CpuLock {
    private var wake: PowerManager.WakeLock? = null
    override val held get() = wake?.isHeld == true

    override fun acquire(millis: Long) {
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CordiHost:LinuxSession")
        lock.setReferenceCounted(false)
        wake = lock
        lock.acquire(millis)
    }

    override fun release() {
        wake?.release()
        wake = null
    }
}

private data class Notice(
    val backend: Backend?, val phase: Phase, val run: Long, val until: Long, val failed: Boolean
) {
    constructor(host: HostState, power: PowerState) :
        this(host.backend, host.phase, host.runId, power.until, power.failed)
}

/** Only the UI starts a session. A notification can release CPU time or
 * shut down its own run, never launch, extend or restart an environment. */
class SessionService : Service() {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var owner: HostController? = null
    private var session: String? = null
    private var updates: Job? = null
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            owner?.power?.refresh()
        }
    }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "运行中的环境", NotificationManager.IMPORTANCE_LOW)
        )
        ContextCompat.registerReceiver(this, screen, IntentFilter(Intent.ACTION_SCREEN_ON).apply {
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val controller = (application as HostApplication).controller
        val power = controller.power
        val id = intent?.getStringExtra(SESSION_ID)
        val notice = Notice(controller.state.value, power.state.value)
        if (intent?.action != null) {
            if (id != null && session == id && power.owns(id) &&
                intent.data == actionTarget(id, notice)) {
                when (intent.action) {
                    STOP -> controller.stop()
                    RELEASE -> controller.awakeFor(AwakeTime.NORMAL)
                }
            }
            if (!controller.state.value.busy) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (id == null || !power.owns(id)) {
            if (!controller.state.value.busy) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (session == id) return START_NOT_STICKY
        if (!publish(id, notice)) {
            controller.serviceRejected(id)
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        updates?.cancel()
        owner = controller
        session = id
        if (!controller.serviceReady(id, SessionCpuLock(getSystemService(PowerManager::class.java)))) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        updates = scope.launch {
            var shown = notice
            combine(controller.state, power.state) { host, cpu -> Notice(host, cpu) }
                .distinctUntilChanged().collect { next ->
                    if (power.owns(id) && shown != next) {
                        // Keep the foreground notification accurate even if the
                        // system currently hides it for lack of notification permission.
                        if (publish(id, next)) shown = next
                    }
                }
        }
        return START_NOT_STICKY
    }

    private fun publish(id: String, notice: Notice): Boolean {
        val message = notification(id, notice)
        // Android may disallow promotion after startForegroundService()
        // succeeds, e.g. when visibility changes between the two calls.
        try {
            startForeground(NOTIFICATION, message)
            return true
        } catch (e: RuntimeException) {
            if (e !is SecurityException && e !is IllegalStateException) throw e
            Log.w("CordiSession", "Foreground service rejected: ${e.javaClass.simpleName}")
            return false
        }
    }

    override fun onDestroy() {
        scope.cancel()
        session?.let { owner?.serviceLost(it) }
        unregisterReceiver(screen)
        super.onDestroy()
    }

    private fun actionTarget(id: String, state: Notice): Uri =
        Uri.Builder().scheme("cordihost").authority("session").appendPath(id)
            .appendPath(state.run.toString()).appendPath(state.until.toString()).build()

    private fun notification(id: String, state: Notice): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        fun button(action: String, title: String): Notification.Action {
            // Extras do not participate in PendingIntent identity. Include
            // the launch, run and deadline in the immutable data URI as well.
            val target = Intent(this, SessionService::class.java).setAction(action)
                .setData(actionTarget(id, state)).putExtra(SESSION_ID, id)
            val pending = PendingIntent.getService(this, 0, target, PendingIntent.FLAG_IMMUTABLE)
            val builder = Notification.Action.Builder(null, title, pending)
            if (Build.VERSION.SDK_INT >= 31) builder.setAuthenticationRequired(true)
            return builder.build()
        }
        val name = when (state.backend) {
            Backend.NATIVE -> "本机终端"
            Backend.AVF -> "Debian · AVF"
            Backend.PROTECTED -> "Debian · Protected AVF"
            Backend.SOFTWARE -> "Debian · 软件模拟"
            null -> "CordiHost"
        }
        val status = when (state.phase) {
            Phase.PREPARING -> "准备中"
            Phase.BOOTING -> "启动中"
            Phase.STOPPING -> "正在停止"
            else -> "运行中"
        }
        val timed = state.until > 0
        val detail = when {
            state.phase == Phase.STOPPING -> "正在关闭会话"
            state.failed -> "无法保持 CPU 唤醒，点按查看"
            timed -> "锁屏运行中，倒计时结束后恢复省电"
            else -> "省电模式 · 点按返回工作区"
        }
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("$name · $status")
            .setContentText(detail)
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(timed)
            .setSmallIcon(R.drawable.ic_notification)
            .apply {
                if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                if (timed) {
                    setWhen(System.currentTimeMillis() + state.until - SystemClock.elapsedRealtime())
                    setUsesChronometer(true)
                    setChronometerCountDown(true)
                }
                if (state.phase != Phase.STOPPING) {
                    if (timed) addAction(button(RELEASE, "恢复省电"))
                    addAction(button(STOP, "停止会话"))
                }
            }.build()
    }

    companion object {
        internal const val CHANNEL = "active_session"
        internal const val SESSION_ID = "io.github.cordihost.SESSION_ID"
        private const val NOTIFICATION = 73
        private const val STOP = "io.github.cordihost.STOP"
        private const val RELEASE = "io.github.cordihost.RELEASE"
    }
}
