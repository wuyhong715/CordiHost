package io.github.cordihost.host

import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class AwakeTime(val minutes: Int) {
    NORMAL(0), HALF_HOUR(30), TWO_HOURS(120), EIGHT_HOURS(480);

    val millis get() = minutes * 60_000L
}

internal data class PowerState(
    val duration: AwakeTime = AwakeTime.NORMAL,
    val attached: Boolean = false,
    val until: Long = 0L,
    val failed: Boolean = false
) {
    val awake get() = until > 0
}

internal interface CpuLock {
    val held: Boolean
    fun acquire(millis: Long)
    fun release()
}

/** Main-thread owner. A user launch has one lifetime, even when AVF fails
 * and a new terminal run replaces it. No choice survives process death. */
internal class SessionPower(
    private val scope: CoroutineScope,
    private val elapsed: () -> Long
) {
    private val current = MutableStateFlow(PowerState())
    val state = current.asStateFlow()
    private var owner: String? = null
    private var lock: CpuLock? = null
    private var timer: Job? = null

    fun begin(): String {
        check(owner == null)
        return UUID.randomUUID().toString().also { owner = it }
    }

    fun owns(id: String?) = id != null && owner == id

    /** Only the foreground service can attach the actual Android wake lock. */
    fun attach(id: String, cpu: CpuLock): Boolean {
        if (!owns(id) || lock != null) return false
        lock = cpu
        choose(current.value.duration)
        return true
    }

    /** Before startup this arms just the next launch. During a session a
     * second selection starts a fresh, bounded period from this moment. */
    fun choose(duration: AwakeTime) {
        release()
        val cpu = lock
        val selected = PowerState(duration, attached = cpu != null)
        if (duration == AwakeTime.NORMAL || cpu == null) {
            current.value = selected
            return
        }
        val deadline = elapsed() + duration.millis
        try {
            cpu.acquire(duration.millis)
            check(cpu.held)
        } catch (_: RuntimeException) {
            release()
            current.value = PowerState(attached = true, failed = true)
            return
        }
        current.value = selected.copy(until = deadline)
        schedule(deadline)
    }

    private fun schedule(deadline: Long) {
        timer?.cancel()
        timer = scope.launch {
            delay((deadline - elapsed()).coerceAtLeast(1))
            refresh()
        }
    }

    /** Android handler time can pause in deep sleep. Reconcile against
     * elapsedRealtime on resume and on exit from device idle as well. */
    fun refresh() {
        val state = current.value
        if (!state.awake) return
        if (elapsed() >= state.until || lock?.held != true) choose(AwakeTime.NORMAL)
        else schedule(state.until)
    }

    fun finish(id: String) {
        if (!owns(id)) return
        release()
        lock = null
        owner = null
        current.value = PowerState()
    }

    private fun release() {
        timer?.cancel()
        timer = null
        lock?.let { if (it.held) it.release() }
    }
}
