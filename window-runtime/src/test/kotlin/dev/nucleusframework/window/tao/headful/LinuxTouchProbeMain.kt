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
 * Target app of `scripts/linux-touch-e2e.sh` (#1110): a Tao window printing one
 * `[touch] <event> <type> <id> <was pressed>><pressed>` line per pointer change
 * Compose receives. The fingers and the mouse are the headless GNOME Shell's
 * virtual devices.
 */
object LinuxTouchProbeMain {
    private const val WATCHDOG_MS = 120_000L
    private const val WATCHDOG_EXIT_CODE = 42

    @JvmStatic
    fun main(args: Array<String>) {
        thread(isDaemon = true, name = "touch-probe-watchdog") {
            Thread.sleep(WATCHDOG_MS)
            Runtime.getRuntime().halt(WATCHDOG_EXIT_CODE)
        }
        taoApplication {
            DecoratedWindow(
                onCloseRequest = ::exitApplication,
                state = rememberWindowState(size = DpSize(500.dp, 400.dp)),
                title = "nucleus-touch-target",
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color(0xFF3366AA))
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    event.changes.forEach {
                                        println(
                                            "[touch] ${event.type} ${it.type} ${it.id.value} " +
                                                "${it.previousPressed}>${it.pressed} ${it.position}",
                                        )
                                    }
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
