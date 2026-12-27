package io.github.cordihost

import io.github.cordihost.host.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SessionPowerTest {
    private class Lock : CpuLock {
        var acquisitions = mutableListOf<Long>()
        var releases = 0
        var reject = false
        override var held = false
        override fun acquire(millis: Long) {
            check(!held)
            if (reject) throw SecurityException()
            held = true
            acquisitions.add(millis)
        }

        override fun release() {
            check(held)
            releases++
            held = false
        }
    }

    @Test fun foregroundServiceIsEnoughByDefaultAndOldActionsCannotOwnNewRuns() = runBlocking {
        val power = SessionPower(this) { 100L }
        val cpu = Lock()
        val first = power.begin()
        assertFalse(power.attach("stale", cpu))
        assertTrue(power.attach(first, cpu))
        assertFalse(power.attach(first, cpu))
        assertFalse(cpu.held)
        assertTrue(power.state.value.attached)
        power.finish(first)
        val second = power.begin()
        assertNotEquals(first, second)
        assertTrue(power.attach(second, cpu))
        power.choose(AwakeTime.TWO_HOURS)
        power.finish(first)
        assertTrue(power.owns(second) && !power.owns(first) && !power.owns(null))
        assertTrue(cpu.held)
        power.finish(second)
        power.finish(second)
        assertEquals(1, cpu.releases)
        assertEquals(PowerState(), power.state.value)
    }

    @Test fun armingIsOneShotAndNeverHoldsTheCpuBeforeServiceReadiness() = runBlocking {
        val power = SessionPower(this) { 100L }
        val cpu = Lock()
        power.choose(AwakeTime.HALF_HOUR)
        assertFalse(power.state.value.awake)
        val first = power.begin()
        power.finish(first) // startForegroundService failed
        assertEquals(PowerState(), power.state.value)
        power.choose(AwakeTime.HALF_HOUR)
        val next = power.begin()
        assertTrue(power.attach(next, cpu))
        assertEquals(listOf(1_800_000L), cpu.acquisitions)
        assertEquals(1_800_100L, power.state.value.until)
        power.finish(next)
        assertFalse(cpu.held)
        val later = power.begin()
        assertTrue(power.attach(later, cpu))
        assertFalse(cpu.held)
        power.finish(later)
    }

    @Test fun renewalDoesNotAccumulateAndElapsedDeadlineWinsAfterDeviceSleep() = runBlocking {
        var elapsed = 32L
        val power = SessionPower(this) { elapsed }
        val cpu = Lock()
        val id = power.begin()
        assertTrue(power.attach(id, cpu))
        power.choose(AwakeTime.HALF_HOUR)
        elapsed += 60_000
        power.choose(AwakeTime.EIGHT_HOURS)
        val due = elapsed + 28_800_000L
        assertEquals(due, power.state.value.until)
        elapsed = due - 1
        power.refresh()
        assertTrue(cpu.held)
        elapsed++
        power.refresh()
        assertFalse(cpu.held || power.state.value.awake)
        assertEquals(2, cpu.releases)
        assertTrue(power.owns(id))
        assertEquals(PowerState(attached = true), power.state.value)
        power.finish(id)
    }

    @Test fun deniedOrAlreadyReleasedWakeLockDoesNotInterruptLinux() = runBlocking {
        val power = SessionPower(this) { 123L }
        val cpu = Lock()
        val id = power.begin()
        assertTrue(power.attach(id, cpu))
        cpu.reject = true
        power.choose(AwakeTime.TWO_HOURS)
        assertEquals(PowerState(attached = true, failed = true), power.state.value)
        cpu.reject = false
        power.choose(AwakeTime.HALF_HOUR)
        assertTrue(cpu.held)
        cpu.held = false // independently released by Android's timeout
        power.refresh()
        assertEquals(PowerState(attached = true), power.state.value)
        assertTrue(power.owns(id))
        power.choose(AwakeTime.TWO_HOURS)
        power.choose(AwakeTime.NORMAL)
        assertFalse(cpu.held)
        assertEquals(1, cpu.releases)
        power.finish(id)
    }
}
