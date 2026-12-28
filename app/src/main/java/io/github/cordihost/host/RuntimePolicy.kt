package io.github.cordihost.host

enum class Access {
    MISSING, OFFLINE, OUTDATED, NEEDS_CONSENT, REQUESTING, DENIED, GRANTED, ROOT_CONSENT, FAILED
}

enum class Capability {
    UNCHECKED, CHECKING, WRONG_ABI, OLD_ANDROID, NO_IMAGE, NO_TOOL, NO_VM,
    PROTECTED_ONLY, PERMISSION, UNAVAILABLE, CUSTOM_CANDIDATE
}

enum class Backend { AVF, PROTECTED, SOFTWARE, NATIVE }
val Backend.isAvf: Boolean get() = this == Backend.AVF || this == Backend.PROTECTED
enum class NetworkMode { OFFLINE, HTTPS, INTERNET }
enum class Preference { AUTO, AVF, PROTECTED, SOFTWARE, NATIVE }
enum class Phase { IDLE, PREPARING, BOOTING, ACTIVE, STOPPING, FAILED }

data class Probe(
    val capability: Capability,
    val detail: String = "",
    /** The hypervisor reported that protected VMs can be created. */
    val protectedVm: Boolean = false,
    /** The hypervisor reported that non-protected VMs can be created. */
    val nonProtectedVm: Boolean = false
)

object RuntimePolicy {
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    val memoryChoices = listOf(1024, 1536, 2048, 3072, 4096, 6144, 8192, 10240, 12288, 16384, 20480, 24576, 32768)
    val diskChoices = listOf(4, 8, 16, 32, 64, 128, 256, 512, 1024)
    const val GIB = 1024L * 1024 * 1024
    const val MATCH_HOST = 0

    /** On a dual-core phone two TCG workers can crowd out Android input,
     * especially while a virtual keyboard or the WebView is starting. */
    fun defaultSoftwareCpus(processors: Int): Int = if (processors <= 2) 1 else 2

    /** The two original values work across AVF revisions. Fixed counts
     * above one require a newer vm parser and enough host processors. */
    fun topology(count: Int, fixedLimit: Int): String {
        require(fixedLimit >= 1 && count in MATCH_HOST..fixedLimit)
        return when (count) {
            MATCH_HOST -> "match_host"
            1 -> "one_cpu"
            else -> "cpu_count=$count"
        }
    }

    fun fixedCpuLimit(processors: Int, countHelp: Int?, invalidHelp: Int?): Int =
        if (processors > 1 && countHelp == 0 && invalidHelp == 2) processors else 1

    fun diskBytes(gib: Int): Long {
        require(gib in diskChoices)
        return gib * GIB
    }

    fun networkMode(saved: String?, existing: Boolean, wasHttps: Boolean): NetworkMode =
        NetworkMode.entries.firstOrNull { it.name == saved } ?: when {
            wasHttps -> NetworkMode.HTTPS
            existing -> NetworkMode.OFFLINE
            else -> NetworkMode.INTERNET
        }

    fun shouldRequest(access: Access, foreground: Boolean, alreadyAsked: Boolean): Boolean =
        foreground && !alreadyAsked && access == Access.NEEDS_CONSENT

    fun decide(preference: Preference, access: Access, capability: Capability): Backend? =
        decide(preference, access, Probe(
            capability,
            protectedVm = capability == Capability.PROTECTED_ONLY,
            nonProtectedVm = capability == Capability.CUSTOM_CANDIDATE
        ))

    fun decide(preference: Preference, access: Access, probe: Probe): Backend? {
        val canAttempt = access == Access.GRANTED && probe.nonProtectedVm
        val canAttemptProtected = access == Access.GRANTED && probe.protectedVm
        return when (preference) {
            Preference.AVF -> if (canAttempt) Backend.AVF else null
            Preference.PROTECTED -> if (canAttemptProtected) Backend.PROTECTED else null
            Preference.SOFTWARE -> Backend.SOFTWARE
            Preference.NATIVE -> Backend.NATIVE
            Preference.AUTO -> when {
                canAttempt -> Backend.AVF
                access == Access.REQUESTING || probe.capability == Capability.CHECKING -> null
                else -> Backend.NATIVE
            }
        }
    }

    fun deviceLimit(sdk: Int, machine: String): Capability? = when {
        sdk < 35 -> Capability.OLD_ANDROID
        machine !in setOf("aarch64", "arm64") -> Capability.WRONG_ABI
        else -> null
    }

    fun parseVmInfo(code: Int, output: String): Probe {
        val lines = output.lineSequence().map { it.trim() }.toSet()
        val protected = lines.any {
            it == "Only protected VMs are supported." ||
                it == "Both protected and non-protected VMs are supported."
        }
        val nonProtected = lines.any {
            it == "Only non-protected VMs are supported." ||
                it == "Both protected and non-protected VMs are supported."
        }
        val state = when {
            "VMs are not supported." in lines -> Capability.NO_VM
            "Only protected VMs are supported." in lines -> Capability.PROTECTED_ONLY
            code != 0 -> Capability.UNAVAILABLE
            "Both protected and non-protected VMs are supported." in lines ||
                "Only non-protected VMs are supported." in lines -> Capability.CUSTOM_CANDIDATE
            else -> Capability.UNAVAILABLE
        }
        val usable = code == 0
        return Probe(state, output.trim().take(1400),
            protectedVm = usable && protected, nonProtectedVm = usable && nonProtected)
    }
}
