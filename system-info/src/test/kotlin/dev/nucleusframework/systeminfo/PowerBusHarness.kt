package dev.nucleusframework.systeminfo

import dev.nucleusframework.core.runtime.Platform
import java.io.BufferedWriter
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertNotNull
import kotlin.test.fail

/**
 * A private dbus-daemon (both the session and the system bus of the children point at it), the
 * fake services of `fake_power_services.py` and [PowerProbe] child JVMs. Skipped (null bus) when
 * dbus-daemon or python3-gi is missing.
 */
internal class PowerBusHarness : AutoCloseable {
    private val processes = mutableListOf<Process>()

    /** A line-oriented child process. Lines are kept until a matching [await] takes them. */
    inner class Child(
        val process: Process,
        private val name: String,
    ) {
        private val lines = mutableListOf<String>()
        private val lock = Object()
        private val stdin: BufferedWriter = process.outputStream.bufferedWriter()

        init {
            thread(isDaemon = true, name = "$name-reader") {
                process.inputStream.bufferedReader().lineSequence().forEach { line ->
                    trace?.let { File(it).appendText("[$name] $line\n") }
                    synchronized(lock) {
                        lines += line
                        lock.notifyAll()
                    }
                }
            }
        }

        /** Takes the first line matching [pattern], waiting up to [timeoutMs]; `null` on timeout. */
        fun poll(
            pattern: Regex,
            timeoutMs: Long = 5_000,
        ): String? {
            val deadline = System.currentTimeMillis() + timeoutMs
            synchronized(lock) {
                while (true) {
                    val index = lines.indexOfFirst { pattern.matches(it) }
                    if (index >= 0) return lines.removeAt(index)
                    val left = deadline - System.currentTimeMillis()
                    if (left <= 0) return null
                    lock.wait(left)
                }
            }
        }

        fun await(
            pattern: String,
            timeoutMs: Long = 5_000,
        ): String =
            poll(Regex(pattern), timeoutMs)
                ?: fail("$name: no line matching /$pattern/ within $timeoutMs ms; unread: ${pending()}")

        /** Lines nobody took yet. */
        fun pending(): List<String> = synchronized(lock) { lines.toList() }

        /** Drops the unread lines matching [pattern]; returns them. */
        fun drain(pattern: Regex): List<String> =
            synchronized(lock) {
                val taken = lines.filter { pattern.matches(it) }
                lines.removeAll(taken)
                taken
            }

        fun send(line: String) {
            stdin.write(line)
            stdin.newLine()
            stdin.flush()
        }
    }

    /** The fake services: [command] waits for their `ok`, [value] for the `VALUE` line before it. */
    inner class Services(
        val child: Child,
    ) {
        fun command(line: String) {
            child.send(line)
            child.await("ok", COMMAND_TIMEOUT_MS)
        }

        fun value(line: String): String {
            child.send(line)
            val value = child.await("VALUE .*", COMMAND_TIMEOUT_MS).removePrefix("VALUE ")
            child.await("ok", COMMAND_TIMEOUT_MS)
            return value
        }

        fun inhibitors(): String = value("inhibitors")

        /** Polls [inhibitors] until it reads [expected]; fails with the last reading. */
        fun awaitInhibitors(
            expected: String,
            timeoutMs: Long = COMMAND_TIMEOUT_MS,
            context: () -> String = { "" },
        ) = awaitValue("inhibitors", expected, timeoutMs, context)

        /**
         * Polls [value] of [line] until it reads [expected]; fails with the last reading. For
         * what the probe releases with a D-Bus call: a call that timed out on a loaded machine
         * (2 s) still reaches the fake, after the probe has moved on.
         */
        fun awaitValue(
            line: String,
            expected: String,
            timeoutMs: Long = COMMAND_TIMEOUT_MS,
            context: () -> String = { "" },
        ) {
            val deadline = System.currentTimeMillis() + timeoutMs
            var last = value(line)
            while (last != expected && System.currentTimeMillis() < deadline) {
                Thread.sleep(INHIBITOR_POLL_MS)
                last = value(line)
            }
            if (last != expected) fail("$line: expected <$expected>, actual <$last>. ${context()}")
        }
    }

    /** A [PowerProbe] in `watch` mode: [command] waits for its `ack`. */
    inner class Probe(
        val child: Child,
    ) {
        fun command(line: String) {
            child.send(line)
            child.await("ack", COMMAND_TIMEOUT_MS)
        }
    }

    /** Writes [text] into the `POWER_E2E_TRACE` file, between the children's lines. */
    fun mark(text: String) {
        trace?.let { File(it).appendText("[test] t=${System.nanoTime()} $text\n") }
    }

    var bus: String? = null
        private set

    fun start(): Boolean {
        if (Platform.Current != Platform.Linux) return false
        if (!File("/usr/bin/dbus-daemon").canExecute() || !File(PYTHON).canExecute()) return false
        val hasGi = ProcessBuilder(PYTHON, "-c", "from gi.repository import Gio").start().waitFor() == 0
        if (!hasGi) return false
        // No <servicedir>: the stock config would D-Bus-activate the real portal on this bus.
        val config =
            File.createTempFile("nucleus-power-bus", ".conf").apply {
                deleteOnExit()
                writeText(
                    """
                    <busconfig>
                      <type>session</type>
                      <listen>unix:tmpdir=/tmp</listen>
                      <policy context="default">
                        <allow send_destination="*" eavesdrop="true"/>
                        <allow eavesdrop="true"/>
                        <allow own="*"/>
                      </policy>
                    </busconfig>
                    """.trimIndent(),
                )
            }
        val daemon =
            ProcessBuilder("dbus-daemon", "--config-file=${config.absolutePath}", "--nofork", "--print-address=1")
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
                .also(processes::add)
        bus = daemon.inputStream.bufferedReader().readLine() ?: fail("dbus-daemon printed no address")
        return true
    }

    fun services(
        services: String,
        vararg options: String,
    ): Services {
        val script = File(javaClass.getResource("/fake_power_services.py")!!.toURI())
        val child = Child(launch(listOf(PYTHON, "-I", script.absolutePath, services) + options), "fake")
        assertNotNull(child.poll(Regex("ready"), COMMAND_TIMEOUT_MS), "fake services '$services' did not start")
        return Services(child)
    }

    /** A [PowerProbe] child; on the private bus unless [hostBuses] (the machine's own buses). */
    fun probe(
        mode: String,
        vararg args: String,
        sandboxed: Boolean = false,
        hostBuses: Boolean = false,
    ): Child {
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val command =
            listOf(
                java,
                "-Dnucleus.systeminfo.power.sandboxed=$sandboxed",
                "-cp",
                System.getProperty("java.class.path"),
            ) +
                listOf(PowerProbe::class.java.name, mode) + args
        return Child(launch(command, hostBuses), "probe")
    }

    fun watch(
        sandboxed: Boolean = false,
        hostBuses: Boolean = false,
    ): Probe =
        Probe(probe("watch", sandboxed = sandboxed, hostBuses = hostBuses))
            .also { it.child.await("COLLECTING", COMMAND_TIMEOUT_MS) }

    private fun launch(
        command: List<String>,
        hostBuses: Boolean = false,
    ): Process {
        val builder = ProcessBuilder(command)
        val log = trace?.let { File("$it.stderr") }
        if (log !=
            null
        ) {
            builder.redirectError(ProcessBuilder.Redirect.appendTo(log))
        } else {
            builder.redirectError(ProcessBuilder.Redirect.INHERIT)
        }
        if (!hostBuses) {
            builder.environment()["DBUS_SESSION_BUS_ADDRESS"] = bus!!
            builder.environment()["DBUS_SYSTEM_BUS_ADDRESS"] = bus!!
        }
        return builder.start().also(processes::add)
    }

    override fun close() {
        processes.asReversed().forEach { it.destroyForcibly().waitFor(5, TimeUnit.SECONDS) }
    }

    companion object {
        // POWER_E2E_TRACE=<file> appends every child line there, to read a failure afterwards.
        private val trace: String? = System.getenv("POWER_E2E_TRACE")
        const val PYTHON = "/usr/bin/python3"
        const val COMMAND_TIMEOUT_MS = 15_000L
        const val INHIBITOR_POLL_MS = 20L
        const val ALL = "login1,upower,ppd,portal-profile,portal-inhibit"
    }
}
