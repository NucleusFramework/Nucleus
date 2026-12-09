package dev.nucleusframework.window.tao

import dev.nucleusframework.window.tao.dispatch.DelayScheduler
import dev.nucleusframework.window.tao.dispatch.TaoMainDispatcher
import dev.nucleusframework.window.tao.ffi.NativeTaoGlBridge
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.coroutines.EmptyCoroutineContext

internal interface WindowsGraphicsRecoveryHost : GraphicsRecoveryHost {
    val windowEglAttachment: Long get() = 0L

    fun onEglDisplayReset() {}

    fun restoreTransparency(): Int = 0
}

/** Owns one recovery attempt at a time, on the Tao event-loop thread between render passes. */
internal object WindowsGraphicsRecovery {
    private val hosts = linkedSetOf<WindowsGraphicsRecoveryHost>()
    private val logger = Logger.getLogger(WindowsGraphicsRecovery::class.java.name)
    private var recoveryPending = false

    fun register(host: WindowsGraphicsRecoveryHost) {
        hosts.add(host)
    }

    fun unregister(host: WindowsGraphicsRecoveryHost) {
        hosts.remove(host)
    }

    fun deviceLost(host: WindowsGraphicsRecoveryHost) {
        host.stopGraphics()
        if (recoveryPending || TaoApplication.graphicsRecoveryFailed) return

        recoveryPending = true
        TaoMainDispatcher.dispatch(EmptyCoroutineContext) {
            recoverDisplay()
        }
    }

    private fun recoverDisplay() {
        val participants = hosts.toList()
        if (participants.isEmpty()) {
            recoveryPending = false
            return
        }

        val recreated =
            runCatching { resetRenderers(participants) }
                .onFailure { logger.log(Level.WARNING, "Failed to rebuild EGL renderers", it) }
                .getOrDefault(false)
        if (!recreated) {
            complete(recovered = false)
            return
        }

        finishDisplayRecovery(participants, System.nanoTime() + TimeUnit.SECONDS.toNanos(10))
    }

    private fun resetRenderers(participants: List<WindowsGraphicsRecoveryHost>): Boolean {
        val attachments = participants.map { it.windowEglAttachment }.filter { it != 0L }.toLongArray()
        return rebuildGraphicsAfterReset(participants) {
            if (!NativeTaoGlBridge.nativeResetDisplay(attachments)) return@rebuildGraphicsAfterReset false

            participants.forEach { it.onEglDisplayReset() }
            true
        }
    }

    private fun finishDisplayRecovery(
        participants: List<WindowsGraphicsRecoveryHost>,
        deadlineNanos: Long,
    ) {
        val liveHosts = participants.filter { it in hosts }
        if (liveHosts.isEmpty()) {
            recoveryPending = false
            return
        }

        // DWM may still be restoring composition after EGL is available again.
        val alphaFailure = liveHosts.firstNotNullOfOrNull { host -> host.restoreTransparency().takeIf { it < 0 } }
        if (alphaFailure != null && System.nanoTime() < deadlineNanos) {
            DelayScheduler.schedule({
                TaoMainDispatcher.dispatch(EmptyCoroutineContext) {
                    finishDisplayRecovery(participants, deadlineNanos)
                }
            }, 200, TimeUnit.MILLISECONDS)
            return
        }

        if (alphaFailure != null) {
            logger.warning("Failed to restore DWM transparency: 0x" + alphaFailure.toUInt().toString(16))
            complete(recovered = false)
            return
        }
        liveHosts.forEach { it.resumeGraphics() }
        complete(recovered = true)
    }

    private fun complete(recovered: Boolean) {
        recoveryPending = false
        TaoApplication.reportGraphicsDeviceLost(recovered)
    }
}
