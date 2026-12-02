package dev.nucleusframework.mediaplayer.linux

import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * #995: GStreamer's segtrap installs a SIGSEGV handler around every plugin load that exits the
 * process. The JVM raises SIGSEGV on purpose (safepoint polls, implicit null checks), so a Java
 * thread reaching a safepoint while GStreamer loaded a plugin ended the JVM with exit 255.
 *
 * A child JVM initialises the bridge with a fresh registry scanned in-process
 * (`GST_REGISTRY_FORK=no`, as when `gst-plugin-scanner` is missing), hundreds of plugin loads,
 * while other threads force safepoints. Before the fix it died on every run.
 */
class GstSegtrapTest {
    @Test
    fun pluginScanSurvivesJvmSafepoints() {
        assumeTrue("Linux only", System.getProperty("os.name").startsWith("Linux"))
        repeat(RUNS) {
            val registry = Files.createTempDirectory("nucleus-gst-registry").toFile()
            try {
                val exit = runChild(File(registry, "registry.bin"))
                assumeTrue("GStreamer or libnucleus_mediaplayer unavailable", exit != SKIP)
                assertEquals(0, exit, "the JVM died during GStreamer's plugin scan (exit $exit)")
            } finally {
                registry.deleteRecursively()
            }
        }
    }

    private fun runChild(registry: File): Int {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process =
            ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), GstSegtrapChild::class.java.name)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .apply {
                    environment()["GST_REGISTRY"] = registry.path
                    environment()["GST_REGISTRY_FORK"] = "no"
                }.start()
        check(process.waitFor(TIMEOUT_S, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            "child timed out"
        }
        return process.exitValue()
    }

    private companion object {
        const val RUNS = 3
        const val TIMEOUT_S = 120L
    }
}

internal const val SKIP = 3

/** Initialises GStreamer through the bridge while other threads keep raising SIGSEGV. */
internal object GstSegtrapChild {
    @Volatile private var done = false

    @Volatile private var sink: Any? = null

    @JvmStatic
    fun main(args: Array<String>) {
        repeat(STRESS_THREADS) {
            Thread {
                var n = 0L
                while (!done) {
                    sink = ByteArray(ALLOCATION)
                    if (++n % GC_EVERY == 0L) System.gc() // a safepoint: every Java thread faults on its poll
                }
            }.apply { isDaemon = true }.start()
        }
        val loaded = LinuxMediaBridge.isLoaded
        done = true
        exitProcess(if (loaded) 0 else SKIP)
    }

    private const val STRESS_THREADS = 4
    private const val ALLOCATION = 4096
    private const val GC_EVERY = 20_000L
}
