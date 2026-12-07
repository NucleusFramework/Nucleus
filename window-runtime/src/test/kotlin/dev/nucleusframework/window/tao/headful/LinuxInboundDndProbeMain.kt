package dev.nucleusframework.window.tao.headful

import androidx.compose.foundation.background
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.rememberWindowState
import dev.nucleusframework.window.tao.DecoratedWindow
import dev.nucleusframework.window.tao.taoApplication
import dev.nucleusframework.window.tao.taoPayload
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Target app of `scripts/linux-inbound-dnd-e2e.sh` (#1027): a Tao window filled
 * with a `dragAndDropTarget`, printing one `[dnd] …` line per Compose callback
 * so the script can tell what the scene saw. The drag itself comes from another
 * client (`scripts/linux-inbound-dnd-source.py`), carried by the headless GNOME
 * Shell's virtual pointer.
 *
 * `args[0] == "refuse-first"`: `shouldStartDragAndDrop` refuses the first
 * session only and accepts every later one.
 */
object LinuxInboundDndProbeMain {
    private const val WATCHDOG_MS = 120_000L
    private const val WATCHDOG_EXIT_CODE = 42

    @OptIn(ExperimentalComposeUiApi::class)
    @JvmStatic
    fun main(args: Array<String>) {
        val refuseFirst = args.firstOrNull() == "refuse-first"
        thread(isDaemon = true, name = "dnd-probe-watchdog") {
            Thread.sleep(WATCHDOG_MS)
            Runtime.getRuntime().halt(WATCHDOG_EXIT_CODE)
        }
        taoApplication {
            DecoratedWindow(
                onCloseRequest = ::exitApplication,
                state = rememberWindowState(size = DpSize(500.dp, 400.dp)),
                title = "nucleus-dnd-target",
            ) {
                val target =
                    remember {
                        object : DragAndDropTarget {
                            override fun onStarted(event: DragAndDropEvent) = log("started", event)

                            override fun onEntered(event: DragAndDropEvent) = log("entered", event)

                            override fun onExited(event: DragAndDropEvent) = log("exited", event)

                            override fun onEnded(event: DragAndDropEvent) = log("ended", event)

                            override fun onDrop(event: DragAndDropEvent): Boolean {
                                log("drop", event)
                                return true
                            }
                        }
                    }
                val sessions = remember { AtomicInteger() }
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color(0xFF3366AA))
                        .dragAndDropTarget(
                            shouldStartDragAndDrop = { event ->
                                // `refuse-first`: say no to the first session only, the way an app
                                // filtering on content does; every later session must still work.
                                val accept = !(refuseFirst && sessions.getAndIncrement() == 0)
                                log("shouldStart=$accept", event)
                                accept
                            },
                            target = target,
                        ),
                )
            }
        }
        exitProcess(0)
    }

    private fun log(
        what: String,
        event: DragAndDropEvent,
    ) {
        val payload = runCatching { event.taoPayload }.getOrNull()
        println("[dnd] $what text=${payload?.text} files=${payload?.files} uris=${payload?.uris}")
        System.out.flush()
    }
}
