package dev.nucleusframework.window.tao

/** A renderer that preserves its Compose scene across a graphics device reset. */
internal interface GraphicsRecoveryHost {
    fun canRecoverGraphics(): Boolean

    fun stopGraphics()

    /** Releases host-owned graphics resources and returns the action that rebuilds them. */
    fun releaseGraphics(): () -> Unit

    fun resumeGraphics()
}

/** Runs between render passes. The backend resumes drawing after its display is ready. */
internal fun rebuildGraphicsAfterReset(
    hosts: List<GraphicsRecoveryHost>,
    resetDisplay: () -> Boolean,
): Boolean {
    if (hosts.any { !it.canRecoverGraphics() }) return false

    hosts.forEach { it.stopGraphics() }
    val rebuild = hosts.map { it.releaseGraphics() }
    if (!resetDisplay()) return false

    rebuild.forEach { it() }
    return true
}
