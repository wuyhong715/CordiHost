package io.github.cordihost.host

data class HostState(
    val access: Access = Access.OFFLINE,
    val probe: Probe = Probe(Capability.UNCHECKED),
    val preference: Preference = Preference.AUTO,
    val memory: Int = 1536,
    val https: Boolean = false,
    val online: Boolean = false,
    val disk: Boolean? = null,
    val phase: Phase = Phase.IDLE,
    val localShell: String = "BusyBox",
    val backend: Backend? = null,
    val progress: String = "",
    val error: String? = null,
    val diagnostic: String = "",
    val fallback: String? = null,
    val desktopError: String? = null,
    val hasTermux: Boolean = false,
    val hasX11: Boolean = false,
    val runId: Long = 0,
    val started: Long = 0,
    val ableToForceStop: Boolean = false,
    val deleting: Boolean = false
) {
    val busy: Boolean get() = phase != Phase.IDLE && phase != Phase.FAILED
    val selection: Backend? get() = RuntimePolicy.decide(preference, access, probe.capability)
    val activeGuest: Boolean get() = phase == Phase.ACTIVE && backend == Backend.AVF
}
