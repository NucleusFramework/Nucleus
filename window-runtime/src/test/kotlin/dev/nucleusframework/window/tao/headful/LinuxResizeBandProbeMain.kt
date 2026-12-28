package dev.nucleusframework.window.tao.headful

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.defaultScrollbarStyle
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.rememberDialogState
import androidx.compose.ui.window.rememberWindowState
import dev.nucleusframework.window.tao.DecoratedDialog
import dev.nucleusframework.window.tao.DecoratedWindow
import dev.nucleusframework.window.tao.taoApplication
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Target app of `scripts/linux-resize-band-e2e.py`: a Tao window (and, with
 * `dialog`, a `DecoratedDialog` over it) with a 10 dp scrollbar flush against
 * its right edge, printing every pointer event the scene sees and every scroll
 * and size change, so the driver can tell which edge pixels scroll and which
 * ones start a resize.
 */
object LinuxResizeBandProbeMain {
    private const val WATCHDOG_MS = 300_000L
    private const val WATCHDOG_EXIT_CODE = 42

    @JvmStatic
    fun main(args: Array<String>) {
        thread(isDaemon = true, name = "resize-band-probe-watchdog") {
            Thread.sleep(WATCHDOG_MS)
            Runtime.getRuntime().halt(WATCHDOG_EXIT_CODE)
        }
        taoApplication {
            DecoratedWindow(
                onCloseRequest = ::exitApplication,
                state = rememberWindowState(size = DpSize(500.dp, 400.dp)),
                title = "band-window",
            ) {
                Probe("window")
                if ("dialog" in args) {
                    DecoratedDialog(
                        onCloseRequest = {},
                        state = rememberDialogState(size = DpSize(400.dp, 300.dp)),
                        title = "band-dialog",
                        resizable = true,
                    ) { Probe("dialog") }
                }
            }
        }
        exitProcess(0)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    private fun Probe(name: String) {
        val scroll = rememberScrollState()
        LaunchedEffect(scroll) { snapshotFlow { scroll.value }.collect { log("$name scroll $it") } }
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0xFF3366AA))
                .onSizeChanged { log("$name size ${it.width}x${it.height}") }
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.first()
                            val at = change.position
                            log("$name ${event.type} ${change.type} ${at.x},${at.y}")
                        }
                    }
                },
        ) {
            Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
                repeat(ROWS) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(40.dp)
                            .background(if (it % 2 == 0) Color(0xFF3366AA) else Color(0xFF99BBDD)),
                    )
                }
            }
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(scroll),
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(10.dp),
                style = defaultScrollbarStyle().copy(thickness = 10.dp),
            )
        }
    }

    private const val ROWS = 60

    private fun log(line: String) {
        println("[band] $line")
        System.out.flush()
    }
}
