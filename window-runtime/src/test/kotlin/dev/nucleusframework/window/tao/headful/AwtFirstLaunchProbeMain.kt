package dev.nucleusframework.window.tao.headful

import dev.nucleusframework.window.tao.TaoApplication
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.awt.GraphicsEnvironment
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Child process of `TaoAwtFirstLaunchE2ETest` (#1085): touches AWT before the
 * Tao loop exists, launched without `-XstartOnFirstThread`, so AWT's
 * `NSApplicationAWT` is already running on AppKit's main thread when Tao
 * marshals its loop there. Prints [LAUNCHED_MARKER] from the launch callback
 * and [WINDOW_MARKER] once a window opened, then exits 0.
 */
public object AwtFirstLaunchProbeMain {
    public const val LAUNCHED_MARKER: String = "[awt-first-probe] launched"
    public const val WINDOW_MARKER: String = "[awt-first-probe] window"
    private const val BAILOUT_MS = 30_000L
    private const val BAILOUT_EXIT_CODE = 42
    private const val POLL_MS = 20L

    @OptIn(DelicateCoroutinesApi::class)
    @JvmStatic
    public fun main(args: Array<String>) {
        GraphicsEnvironment.getLocalGraphicsEnvironment()
        println("[awt-first-probe] AWT initialized")
        thread(isDaemon = true, name = "awt-first-probe-bailout") {
            Thread.sleep(BAILOUT_MS)
            Runtime.getRuntime().halt(BAILOUT_EXIT_CODE)
        }
        TaoApplication.run { app ->
            println(LAUNCHED_MARKER)
            val window = app.openWindow(title = "awt-first-probe")
            // Window creation is posted to the loop: wait for the NSWindow on the loop's own
            // thread (reading it from another thread blocks on the main thread).
            GlobalScope.launch(Dispatchers.Main) {
                while (window.nsWindowHandle == null) delay(POLL_MS)
                println(WINDOW_MARKER)
                app.exit()
            }
        }
        exitProcess(0)
    }
}
