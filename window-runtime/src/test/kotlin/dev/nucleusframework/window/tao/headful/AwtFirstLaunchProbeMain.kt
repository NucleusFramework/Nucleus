package dev.nucleusframework.window.tao.headful

import dev.nucleusframework.window.tao.TaoApplication
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.awt.GraphicsEnvironment
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Child process of `TaoAwtFirstLaunchE2ETest` (#1085): touches AWT before the
 * Tao loop exists, so that, launched without `-XstartOnFirstThread`, AWT's
 * `NSApplicationAWT` is already running on AppKit's main thread when Tao
 * marshals its loop there.
 *
 * Prints [LAUNCHED_MARKER] from the launch callback and [WINDOW_MARKER] once a
 * window opened. It then sends `terminate:` to `NSApp`, as the Dock's Quit does:
 * the quit must reach the window as a close request ([CLOSE_REQUESTED_MARKER]),
 * which ends the loop, rather than AppKit ending the process on its own.
 */
public object AwtFirstLaunchProbeMain {
    public const val LAUNCHED_MARKER: String = "[awt-first-probe] launched"
    public const val WINDOW_MARKER: String = "[awt-first-probe] window"
    public const val CLOSE_REQUESTED_MARKER: String = "[awt-first-probe] close requested"
    public const val LOOP_EXITED_MARKER: String = "[awt-first-probe] loop exited"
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
            window.onCloseRequested {
                println(CLOSE_REQUESTED_MARKER)
                app.exit()
            }
            // Window creation is posted to the loop: wait for the NSWindow on the loop's own
            // thread (reading it from another thread blocks on the main thread).
            GlobalScope.launch(Dispatchers.Main) {
                while (window.nsWindowHandle == null) delay(POLL_MS)
                println(WINDOW_MARKER)
                AppKit.terminateApp()
            }
        }
        println(LOOP_EXITED_MARKER)
        exitProcess(0)
    }

    /** `[NSApp terminate:nil]` through FFM, so the probe needs no native code of its own. */
    private object AppKit {
        private val linker = Linker.nativeLinker()
        private val objc = SymbolLookup.libraryLookup("/usr/lib/libobjc.A.dylib", Arena.global())
        private val getClass = function("objc_getClass", ValueLayout.ADDRESS)
        private val registerName = function("sel_registerName", ValueLayout.ADDRESS)
        private val sendNoArgument = function("objc_msgSend", ValueLayout.ADDRESS, ValueLayout.ADDRESS)
        private val sendTerminate =
            linker.downcallHandle(
                objc.find("objc_msgSend").orElseThrow(),
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
            )

        fun terminateApp() {
            val appClass = getClass.invokeWithArguments(cString("NSApplication")) as MemorySegment
            val app =
                sendNoArgument.invokeWithArguments(appClass, selector("sharedApplication")) as MemorySegment
            sendTerminate.invokeWithArguments(app, selector("terminate:"), MemorySegment.NULL)
        }

        private fun selector(name: String): MemorySegment =
            registerName.invokeWithArguments(cString(name)) as MemorySegment

        private fun function(
            name: String,
            vararg arguments: ValueLayout,
        ) = linker.downcallHandle(
            objc.find(name).orElseThrow(),
            FunctionDescriptor.of(ValueLayout.ADDRESS, *arguments),
        )

        /** NUL-terminated copy of [text] (`Arena.allocateFrom` is JDK 22+). */
        private fun cString(text: String): MemorySegment {
            val bytes = text.toByteArray(Charsets.US_ASCII)
            val segment = Arena.global().allocate(bytes.size + 1L)
            bytes.forEachIndexed { i, b -> segment.set(ValueLayout.JAVA_BYTE, i.toLong(), b) }
            segment.set(ValueLayout.JAVA_BYTE, bytes.size.toLong(), 0)
            return segment
        }
    }
}
