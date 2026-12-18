package dev.nucleusframework.window.tao.headful

import dev.nucleusframework.window.tao.TaoApplication
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Child process of `TaoHandleGetterDeadlockE2ETest`: a window redraws without
 * pause on the main thread while a worker thread polls the getters that read
 * the tao window (`nsWindowHandle`, `nativeHandle`, `isMaximized`,
 * `scaleFactor`). On macOS tao answers those getters on the main thread with a
 * `dispatch_sync`; holding the `WINDOWS` lock across that call deadlocked
 * against the main thread taking the same lock to route a `drawRect:`.
 *
 * Prints [DONE_MARKER] once the worker made [ITERATIONS] rounds, then exits 0.
 * A hang dumps every thread and halts with [HANG_EXIT_CODE].
 */
public object HandleGetterDeadlockProbeMain {
    public const val DONE_MARKER: String = "[handle-getter-probe] done"
    public const val HANG_EXIT_CODE: Int = 42
    private const val ITERATIONS = 20_000
    private const val BAILOUT_MS = 45_000L

    @JvmStatic
    public fun main(args: Array<String>) {
        thread(isDaemon = true, name = "handle-getter-probe-bailout") {
            Thread.sleep(BAILOUT_MS)
            println("[handle-getter-probe] HANG — thread dump:")
            Thread.getAllStackTraces().forEach { (t, frames) ->
                println("  \"${t.name}\" ${t.state}")
                frames.forEach { println("      at $it") }
            }
            System.out.flush()
            Runtime.getRuntime().halt(HANG_EXIT_CODE)
        }
        TaoApplication.run { app ->
            val window = app.openWindow(title = "handle-getter-probe")
            // Keep the main thread routing drawRect: through the WINDOWS lock.
            window.onRedrawRequested { window.requestRedraw() }
            window.requestRedraw()
            thread(isDaemon = true, name = "handle-getter-probe-worker") {
                while (window.nsWindowHandle == null) Thread.sleep(1)
                var sink = 0L
                repeat(ITERATIONS) {
                    sink += window.nsWindowHandle ?: 0L
                    sink += window.nativeHandle
                    if (window.isMaximized) sink++
                    sink += window.scaleFactor.toLong()
                }
                println("$DONE_MARKER ($sink)")
                app.exit()
            }
        }
        exitProcess(0)
    }
}
