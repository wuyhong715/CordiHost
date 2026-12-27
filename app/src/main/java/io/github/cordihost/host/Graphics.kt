package io.github.cordihost.host

/** GLES can itself be backed by a software rasterizer. Show the actual
 * driver and avoid raising the capture rate on those devices. */
internal data class Graphics(
    val driver: String = "",
    val active: Boolean = false,
    val fallback: Boolean = false
) {
    val software = listOf("swiftshader", "llvmpipe", "softpipe", "software rasterizer", "lavapipe")
        .any { driver.contains(it, ignoreCase = true) }
}

// Only applies to demand-driven desktops. Retain a single outstanding
// damage request. A static screen still waits for damage or a heartbeat.
internal fun watchInterval(softwareVm: Boolean, graphics: Graphics): Long {
    val faster = graphics.active && !graphics.software && graphics.driver.isNotBlank()
    return when {
        softwareVm && !faster -> 66L
        softwareVm || !faster -> 33L
        else -> 17L
    }
}

internal data class TextureStats(
    val graphics: Graphics,
    val swaps: Long,
    val rebuilds: Long,
    val clipped: Long,
    val uploads: Long,
    val bytes: Long,
    val fullBytes: Long,
    val submitP50Us: Long?,
    val submitP95Us: Long?
)
