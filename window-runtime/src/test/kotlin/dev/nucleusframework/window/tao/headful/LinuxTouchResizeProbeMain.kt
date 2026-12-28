package dev.nucleusframework.window.tao.headful

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.rememberWindowState
import dev.nucleusframework.window.tao.DecoratedWindow
import dev.nucleusframework.window.tao.taoApplication
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Target app of `scripts/linux-touch-resize-e2e.py`: a Tao window printing one
 * `[touch] <event> <pointer type> <x>,<y> …` line per pointer event its scene
 * sees, every pointer included, so the script can tell a touch that reached
 * Compose (and where) from one that resized the window.
 */
object LinuxTouchResizeProbeMain {
    private const val WATCHDOG_MS = 300_000L
    private const val WATCHDOG_EXIT_CODE = 42

    @JvmStatic
    fun main(args: Array<String>) {
        thread(isDaemon = true, name = "touch-resize-probe-watchdog") {
            Thread.sleep(WATCHDOG_MS)
            Runtime.getRuntime().halt(WATCHDOG_EXIT_CODE)
        }
        taoApplication {
            DecoratedWindow(
                onCloseRequest = ::exitApplication,
                state = rememberWindowState(size = DpSize(500.dp, 400.dp)),
                title = "nucleus-touch-resize",
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color(0xFF3366AA))
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val at = event.changes.map { it.position }
                                    val pointers = at.joinToString(" ") { "${it.x},${it.y}" }
                                    println("[touch] ${event.type} ${event.changes.first().type} $pointers")
                                    System.out.flush()
                                }
                            }
                        },
                )
            }
        }
        exitProcess(0)
    }
}
