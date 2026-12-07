package dev.nucleusframework.systeminfo

import dev.nucleusframework.systeminfo.model.PowerEvent
import dev.nucleusframework.systeminfo.model.PowerState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.random.Random
import kotlin.system.exitProcess

internal const val POWER_MONITOR_THREAD = "nucleus-power-monitor"

/**
 * Child-JVM entry point of the power E2E and torture tests. `watch` collects both flows and takes
 * commands on stdin (answered with `ack`); every emission and handler run is printed on stdout.
 */
object PowerProbe {
    private val handlers = mutableListOf<AutoCloseable>()
    private var collectors: List<Job> = emptyList()

    @JvmStatic
    fun main(args: Array<String>) {
        when (args.first()) {
            "oneshot" -> println(format(SystemInfo.powerState() ?: error("no power state")))
            // The first state of the flow, with the fields Linux does not report.
            "first" ->
                runBlocking {
                    val state = SystemInfo.powerStateFlow().first()
                    println(format(state))
                    println("DISPLAY ${state.isDisplayOn} THERMAL ${state.thermalState}")
                }
            "watch" -> runBlocking { watch() }
            "stress" -> runBlocking { stress(args.getOrNull(1)?.toInt() ?: STRESS_CYCLES, args.getOrNull(2)?.toLong()) }
        }
        System.out.flush()
        exitProcess(0)
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.watch() {
        collectors = startCollectors()
        // Both flows are subscribed now: events are not replayed, so the tests wait for this line.
        println("COLLECTING")
        while (true) {
            val line = withContext(Dispatchers.IO) { readLine() }
            if (line == null || line.trim() == "quit") break
            command(line.trim().split(' '))
            println("ack")
            System.out.flush()
        }
        collectors.forEach { it.cancelAndJoin() }
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.command(parts: List<String>) {
        when (parts[0]) {
            "suspend" -> handlers += SystemInfo.onBeforeSuspend(handler("suspend", parts[1].toLong()))
            "shutdown" -> handlers += SystemInfo.onBeforeShutdown(handler("shutdown", parts[1].toLong()))
            "suspend-throw" -> handlers += SystemInfo.onBeforeSuspend { error("handler failure on purpose") }
            // A handler that removes itself while the OS waits for it.
            "suspend-self-close" -> {
                var self: AutoCloseable? = null
                self =
                    SystemInfo.onBeforeSuspend {
                        println("HANDLER suspend self-close")
                        self?.close()
                    }
                handlers += self
            }
            "close" -> {
                handlers.forEach(AutoCloseable::close)
                handlers.clear()
            }
            "stop" -> {
                collectors.forEach { it.cancelAndJoin() }
                collectors = emptyList()
            }
            "start" -> collectors = startCollectors()
            "state" -> println("ONESHOT " + format(SystemInfo.powerState() ?: error("no power state")))
            "threads" -> println("THREADS ${monitorThreads()}")
            // The fields the Linux tests never see, kept out of [format] so its lines stay stable.
            "detail" -> {
                val state = SystemInfo.powerState() ?: error("no power state")
                println("DETAIL display=${state.isDisplayOn} thermal=${state.thermalState}")
            }
        }
    }

    private fun kotlinx.coroutines.CoroutineScope.startCollectors(): List<Job> =
        listOf(
            launch(start = CoroutineStart.UNDISPATCHED) {
                SystemInfo.powerStateFlow().collect { println(format(it)) }
            },
            launch(start = CoroutineStart.UNDISPATCHED) {
                SystemInfo.powerEventsFlow().collect { println(format(it)) }
            },
        )

    private fun handler(
        what: String,
        sleepMs: Long,
    ): () -> Unit =
        {
            println("HANDLER $what begin")
            Thread.sleep(sleepMs)
            println("HANDLER $what end")
        }

    // Start / stop cycles of every kind of user, interleaved at random: a callback outliving its
    // generation, a leaked inhibitor or a thread left behind fails the test reading the output.
    private suspend fun kotlinx.coroutines.CoroutineScope.stress(
        cycles: Int,
        seed: Long?,
    ) {
        val random = Random(seed ?: System.nanoTime())
        // One warm-up cycle of each kind first: the shared bus connections stay open for good.
        SystemInfo.powerStateFlow().first()
        SystemInfo.onBeforeShutdown { }.close()
        settle()
        val fdsBefore = openFds()
        val handlesBefore = windowsHandles()
        repeat(cycles) {
            when (random.nextInt(4)) {
                0 -> SystemInfo.powerStateFlow().first()
                1 -> {
                    val job = launch { SystemInfo.powerEventsFlow().collect { } }
                    if (random.nextBoolean()) kotlinx.coroutines.yield()
                    job.cancelAndJoin()
                }
                2 -> SystemInfo.onBeforeSuspend { }.close()
                else -> {
                    val registration = SystemInfo.onBeforeShutdown { }
                    SystemInfo.powerStateFlow().first()
                    registration.close()
                }
            }
        }
        println("STRESSED")
        settle()
        println("THREADS ${monitorThreads()}")
        val fdsAfter = openFds()
        // The kinds of the new fds (anon_inode:[eventfd], socket:[…] …) explain a failure.
        val leaked = (fdsAfter - fdsBefore.keys).values.groupingBy { it.substringBefore('[') }.eachCount()
        println("FDS ${fdsAfter.size - fdsBefore.size} $leaked")
        if (handlesBefore != null) println("HANDLES $handlesBefore ${windowsHandles()}")
    }

    // The detached monitor threads end on their own: give them a moment.
    private fun settle() {
        val deadline = System.currentTimeMillis() + THREAD_SETTLE_MS
        while (monitorThreads() > 0 && System.currentTimeMillis() < deadline) Thread.sleep(SETTLE_POLL_MS)
    }

    private fun openFds(): Map<String, String> =
        java.io.File("/proc/self/fd").listFiles().orEmpty().associate { fd ->
            fd.name to
                runCatching {
                    java.nio.file.Files
                        .readSymbolicLink(fd.toPath())
                        .toString()
                }.getOrDefault("?")
        }

    // This process's kernel handle count on Windows (events, threads, window resources).
    private fun windowsHandles(): Int? {
        if (!System.getProperty("os.name").startsWith("Windows")) return null
        val pid = ProcessHandle.current().pid()
        val command = "(Get-Process -Id $pid).HandleCount"
        val process = ProcessBuilder("powershell", "-NoProfile", "-Command", command).start()
        val count =
            process.inputStream
                .bufferedReader()
                .readText()
                .trim()
                .toIntOrNull()
        process.waitFor()
        return count
    }

    private const val STRESS_CYCLES = 300
    private const val THREAD_SETTLE_MS = 5_000L
    private const val SETTLE_POLL_MS = 20L

    internal fun monitorThreads() = Thread.getAllStackTraces().keys.count { it.name == POWER_MONITOR_THREAD }

    internal fun format(state: PowerState): String =
        "STATE ${state.powerSource} batteryLow=${state.isBatteryLow} saver=${state.isLowPowerMode} " +
            "locked=${state.isScreenLocked} caps=${state.capabilities.map { it.name }.sorted().joinToString(",")}"

    internal fun format(event: PowerEvent): String =
        when (event) {
            PowerEvent.Suspending -> "EVENT Suspending"
            is PowerEvent.Resumed -> "EVENT Resumed ${event.suspendedMillis}"
            PowerEvent.ShuttingDown -> "EVENT ShuttingDown"
            PowerEvent.ShutdownCancelled -> "EVENT ShutdownCancelled"
        }
}
