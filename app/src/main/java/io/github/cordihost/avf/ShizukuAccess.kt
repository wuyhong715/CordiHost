package io.github.cordihost.avf

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.SystemClock
import androidx.core.content.edit
import io.github.cordihost.host.Access
import io.github.cordihost.host.RuntimePolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku

/** A broker supplies the VM control binder after interactive user approval. */
interface VmAccess : AutoCloseable {
    fun listen()
    fun foreground(value: Boolean)
    fun refresh()
    fun request()
    suspend fun service(): IVirtualMachineHost
    /** Release the operation-specific process without revoking user consent. */
    fun releaseService() {}
}

/** All listener callbacks and changes to the connection run on the main thread. */
class ShizukuAccess(
    private val context: Context,
    private val onChange: (Access) -> Unit,
    private val onLoss: () -> Unit
) : VmAccess {
    private val prefs = context.getSharedPreferences("permission", Context.MODE_PRIVATE)
    private var foreground = false
    private var requestedAt: Long? = null
    private var rootConfirmed = false
    private var pending: CompletableDeferred<IVirtualMachineHost>? = null
    private var connection: ServiceConnection? = null
    private val args = Shizuku.UserServiceArgs(ComponentName(context, VirtualMachineHost::class.java))
        .processNameSuffix("avf").version(1).daemon(false).debuggable(false)
    private val received = Shizuku.OnBinderReceivedListener { refresh() }
    private val dead = Shizuku.OnBinderDeadListener {
        requestedAt = null
        rootConfirmed = false
        disconnected()
        refresh()
    }
    private val result = Shizuku.OnRequestPermissionResultListener { code, _ ->
        if (code == REQUEST) {
            requestedAt = null
            refresh()
        }
    }

    override fun listen() {
        Shizuku.addBinderDeadListener(dead)
        Shizuku.addRequestPermissionResultListener(result)
        Shizuku.addBinderReceivedListenerSticky(received)
    }

    override fun foreground(value: Boolean) {
        foreground = value
        if (value) refresh()
    }

    private fun state(): Access {
        if (!Shizuku.pingBinder()) {
            return if (runCatching {
                    context.packageManager.getApplicationInfo(RuntimePolicy.SHIZUKU_PACKAGE, 0)
                }.isSuccess) Access.OFFLINE else Access.MISSING
        }
        if (Shizuku.getVersion() < 13) return Access.OUTDATED
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            return when (Shizuku.getUid()) {
                2000 -> Access.GRANTED
                0 -> if (rootConfirmed) Access.GRANTED else Access.ROOT_CONSENT
                else -> Access.FAILED
            }
        }
        if (requestedAt?.let { SystemClock.elapsedRealtime() - it < 60000 } == true) return Access.REQUESTING
        return if (Shizuku.shouldShowRequestPermissionRationale() || prefs.getBoolean("asked", false)) {
            Access.DENIED
        } else Access.NEEDS_CONSENT
    }

    override fun refresh() {
        val access = runCatching { state() }.getOrDefault(Access.FAILED)
        if (RuntimePolicy.shouldRequest(access, foreground, prefs.getBoolean("asked", false))) {
            request()
        } else {
            onChange(access)
        }
    }

    override fun request() {
        if (!foreground) return
        runCatching {
            when (val access = state()) {
                Access.ROOT_CONSENT -> {
                    rootConfirmed = true
                    refresh()
                }
                Access.DENIED, Access.NEEDS_CONSENT -> {
                    prefs.edit { putBoolean("asked", true) }
                    requestedAt = SystemClock.elapsedRealtime()
                    onChange(Access.REQUESTING)
                    Shizuku.requestPermission(REQUEST)
                }
                else -> onChange(access)
            }
        }.onFailure {
            requestedAt = null
            onChange(Access.FAILED)
        }
    }

    override suspend fun service(): IVirtualMachineHost {
        check(state() == Access.GRANTED) { "请先授权 Shizuku" }
        pending?.let { return withTimeout(12000) { it.await() } }
        val promise = CompletableDeferred<IVirtualMachineHost>()
        pending = promise
        val next = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (pending !== promise) return
                if (binder == null || !binder.pingBinder()) disconnected()
                else promise.complete(IVirtualMachineHost.Stub.asInterface(binder))
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                if (pending === promise) disconnected()
            }
        }
        connection = next
        return try {
            Shizuku.bindUserService(args, next)
            withTimeout(12000) { promise.await() }
        } catch (failure: Exception) {
            if (pending === promise) releaseService()
            throw failure
        }
    }

    private fun disconnected() {
        pending?.completeExceptionally(IllegalStateException("Shizuku 连接断开"))
        pending = null
        connection = null
        onLoss()
    }

    override fun releaseService() {
        val old = connection
        connection = null
        pending?.cancel()
        pending = null
        if (old != null) runCatching { Shizuku.unbindUserService(args, old, true) }
    }

    override fun close() {
        foreground = false
        Shizuku.removeBinderReceivedListener(received)
        Shizuku.removeBinderDeadListener(dead)
        Shizuku.removeRequestPermissionResultListener(result)
        releaseService()
    }

    private companion object {
        const val REQUEST = 761
    }
}
