package dev.nucleusframework.window.tao.headful

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.rememberWindowState
import dev.nucleusframework.window.tao.DecoratedWindow
import dev.nucleusframework.window.tao.taoApplication
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Target app of `scripts/linux-phone-title-bar-e2e.sh` (#1111): a window with
 * the system's decorations printing `[frame] <outer w>x<outer h> <content w>x<content h>`
 * (physical px) whenever either changes. The difference in height is what GTK
 * draws around the content.
 */
object LinuxPhoneTitleBarProbeMain {
    private const val WATCHDOG_MS = 60_000L
    private const val WATCHDOG_EXIT_CODE = 42
    private const val POLL_MS = 50L
    private val contentSize = AtomicReference(IntSize.Zero)

    @JvmStatic
    fun main(args: Array<String>) {
        thread(isDaemon = true, name = "phone-title-bar-watchdog") {
            Thread.sleep(WATCHDOG_MS)
            Runtime.getRuntime().halt(WATCHDOG_EXIT_CODE)
        }
        taoApplication {
            DecoratedWindow(
                onCloseRequest = ::exitApplication,
                state = rememberWindowState(size = DpSize(300.dp, 400.dp)),
                title = "nucleus-phone-title-bar",
                systemDecorations = true,
            ) {
                Box(Modifier.fillMaxSize().background(Color(0xFF3366AA)).onSizeChanged(contentSize::set))
                LaunchedEffect(Unit) {
                    var last = ""
                    while (true) {
                        val outer = window.outerBoundsPx()
                        val content = contentSize.get()
                        val line = "[frame] ${outer?.get(2)}x${outer?.get(3)} ${content.width}x${content.height}"
                        if (outer != null && line != last) println(line)
                        last = line
                        delay(POLL_MS)
                    }
                }
            }
        }
        exitProcess(0)
    }
}
