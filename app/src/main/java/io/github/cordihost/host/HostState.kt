package io.github.cordihost.host

data class HostState(
    val access: Access = Access.OFFLINE,
    val probe: Probe = Probe(Capability.UNCHECKED),
    val preference: Preference = Preference.AUTO,
    val memory: Int = 1536,
    val deviceMemoryMiB: Int = 0,
    val cpuCount: Int = RuntimePolicy.MATCH_HOST,
    val fixedCpuLimit: Int = 1,
    val diskGiB: Int = 16,
    val networkMode: NetworkMode = NetworkMode.OFFLINE,
    val online: Boolean = false,
    val publicNetwork: Boolean = false,
    val diskCapacity: Int? = null,
    val softwareCapacity: Int? = null,
    val softwareDiskGiB: Int = 16,
    val softwareCpu: Int = RuntimePolicy.defaultSoftwareCpus(Runtime.getRuntime().availableProcessors()),
    val softwareCpuLimit: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
    val guestCapabilities: Set<String> = emptySet(),
    val previews: List<PreviewPort> = emptyList(),
    val previewError: String? = null,
    val bridgeEnabled: Boolean = false,
    val phase: Phase = Phase.IDLE,
    val localShell: String = "BusyBox",
    val backend: Backend? = null,
    val progress: String = "",
    val installPercent: Int? = null,
    val error: String? = null,
    val diagnostic: String = "",
    val fallback: String? = null,
    val preferGles: Boolean = true,
    val avfGfxstream: Boolean = false,
    /** The guest advertised a native scanout profile, but it may still fail
     * when Xorg opens the DRM device. Keep that runtime result separate from
     * the user preference above. */
    val nativeDisplayActive: Boolean = false,
    val nativeDisplayFailed: Boolean = false,
    val softwareVirtioGpu: Boolean = false,
    val desktopError: String? = null,
    val hasTermux: Boolean = false,
    val hasX11: Boolean = false,
    val runId: Long = 0,
    val started: Long = 0,
    val ableToForceStop: Boolean = false,
    val deleting: Boolean = false
) {
    val software: Boolean get() = preference == Preference.SOFTWARE
    val installedGiB: Int? get() = if (software) softwareCapacity else diskCapacity
    val volumeGiB: Int get() = if (software) softwareDiskGiB else diskGiB
    val processorCount: Int get() = if (software) softwareCpu.coerceIn(1, softwareCpuLimit) else cpuCount
    val disk: Boolean? get() = installedGiB?.let { it > 0 }
    val bridgeAvailable: Boolean get() = phase == Phase.ACTIVE && (backend == Backend.NATIVE || "agent-v1" in guestCapabilities)
    val previewAvailable: Boolean get() = activeGuest && "preview-v1" in guestCapabilities
    val busy: Boolean get() = phase != Phase.IDLE && phase != Phase.FAILED
    val selection: Backend? get() = RuntimePolicy.decide(preference, access, probe)
    val activeGuest: Boolean get() = phase == Phase.ACTIVE && (backend?.isAvf == true || backend == Backend.SOFTWARE)
    val workstation: Boolean get() = activeGuest && "surface-v1" in guestCapabilities
    val virtioGpuAvailable: Boolean get() = activeGuest && "virtio-gpu-v1" in guestCapabilities
    val drmAvailable: Boolean get() = activeGuest && "drm-v1" in guestCapabilities
    val eglAvailable: Boolean get() = activeGuest && "egl-userspace-v1" in guestCapabilities
    val vulkanAvailable: Boolean get() = activeGuest && "vulkan-userspace-v1" in guestCapabilities
    val nativeDisplayAvailable: Boolean get() = backend == Backend.AVF && activeGuest && avfGfxstream &&
        "native-display-v1" in guestCapabilities
    val desktopDocuments: Boolean get() = workstation && "document-v1" in guestCapabilities
}

data class PreviewPort(val phone: Int, val guest: Int) {
    init { require(phone in 1024..65535 && guest in 1..65535) }
    val url: String get() = "http://127.0.0.1:$phone/"
}
