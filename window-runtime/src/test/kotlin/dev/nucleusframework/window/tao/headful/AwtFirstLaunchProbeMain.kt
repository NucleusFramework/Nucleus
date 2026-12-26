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
import java.lang.management.ManagementFactory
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
 *
 * Once the loop returned, the host application keeps running: the probe
 * reports the CPU the process burns while idle ([HOST_CPU_MARKER], percent of
 * one core) and the class of `NSApp`'s delegate ([HOST_DELEGATE_MARKER]).
 */
public object AwtFirstLaunchProbeMain {
    public const val LAUNCHED_MARKER: String = "[awt-first-probe] launched"
    public const val WINDOW_MARKER: String = "[awt-first-probe] window"
    public const val CLOSE_REQUESTED_MARKER: String = "[awt-first-probe] close requested"
    public const val LOOP_EXITED_MARKER: String = "[awt-first-probe] loop exited"
    public const val HOST_CPU_MARKER: String = "[awt-first-probe] host cpu="
    public const val HOST_DELEGATE_MARKER: String = "[awt-first-probe] host delegate="
    private const val SETTLE_MS = 300L
    private const val CPU_WINDOW_MS = 1_000L
    private const val PERCENT = 100L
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
        Thread.sleep(SETTLE_MS)
        println("$HOST_CPU_MARKER${idleCpuPercent()}")
        println("$HOST_DELEGATE_MARKER${AppKit.appDelegateClassName()}")
        exitProcess(0)
    }

    /** CPU time the whole process spends over [CPU_WINDOW_MS] of idling, in percent of one core. */
    private fun idleCpuPercent(): Long {
        val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
        val start = os.processCpuTime
        Thread.sleep(CPU_WINDOW_MS)
        val usedNanos = os.processCpuTime - start
        return usedNanos * PERCENT / (CPU_WINDOW_MS * 1_000_000L)
    }

    /** `[NSApp terminate:nil]` through FFM, so the probe needs no native code of its own. */
    private object AppKit {
        private const val MAX_NAME = 256L
        private val linker = Linker.nativeLinker()
        private val objc = SymbolLookup.libraryLookup("/usr/lib/libobjc.A.dylib", Arena.global())
        private val getClass = function("objc_getClass", ValueLayout.ADDRESS)
        private val registerName = function("sel_registerName", ValueLayout.ADDRESS)
        private val className = function("object_getClassName", ValueLayout.ADDRESS)
        private val sendNoArgument = function("objc_msgSend", ValueLayout.ADDRESS, ValueLayout.ADDRESS)
        private val sendTerminate =
            linker.downcallHandle(
                objc.find("objc_msgSend").orElseThrow(),
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
            )

        fun terminateApp() {
            sendTerminate.invokeWithArguments(sharedApplication(), selector("terminate:"), MemorySegment.NULL)
        }

        /** Class name of `[NSApp delegate]`, or `nil`. */
        fun appDelegateClassName(): String {
            val delegate =
                sendNoArgument.invokeWithArguments(
                    sharedApplication(),
                    selector("delegate"),
                ) as MemorySegment
            if (delegate.address() == 0L) return "nil"
            val name = (className.invokeWithArguments(delegate) as MemorySegment).reinterpret(MAX_NAME)
            val bytes =
                generateSequence(0L) { it + 1 }.map { name.get(ValueLayout.JAVA_BYTE, it) }.takeWhile {
                    it !=
                        0.toByte()
                }
            return String(bytes.toList().toByteArray(), Charsets.UTF_8)
        }

        private fun sharedApplication(): MemorySegment {
            val appClass = getClass.invokeWithArguments(cString("NSApplication")) as MemorySegment
            return sendNoArgument.invokeWithArguments(appClass, selector("sharedApplication")) as MemorySegment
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
