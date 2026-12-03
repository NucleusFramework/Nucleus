package dev.nucleusframework.securestorage.e2e

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * A started child whose stdout and stderr are drained as they come (a child printing more than a
 * pipe holds would otherwise block on its own output), so its lines can be read while it runs.
 */
internal class RunningChild(
    val process: Process,
) {
    private val out = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val err = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val readers =
        listOf(
            Thread { process.inputStream.bufferedReader().forEachLine { out += it } },
            Thread { process.errorStream.bufferedReader().forEachLine { err += it } },
        ).onEach {
            it.isDaemon = true
            it.start()
        }

    /** The stdout lines so far. */
    val lines: List<String>
        get() = out.toList()

    /** SIGKILL, then every line it printed. */
    fun kill(): List<String> {
        process.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
        readers.forEach { it.join(5_000) }
        return lines
    }

    /** Waits for the child; its result line (`OK …` / `ERR …`), or how it failed. */
    fun result(timeoutSeconds: Long = 60): String {
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            kill()
            return "TIMEOUT after $timeoutSeconds s"
        }
        readers.forEach { it.join(5_000) }
        return out.lastOrNull { it.startsWith("OK ") || it.startsWith("ERR ") }
            ?: "NO RESULT (exit ${process.exitValue()}): ${out.takeLast(20)} ${err.takeLast(40)}"
    }
}

/** Runs [E2eChild] in a new JVM with this test's classpath. */
internal object ChildJvm {
    private val java = File(System.getProperty("java.home"), "bin/java").path

    fun command(vararg args: String): List<String> =
        listOf(java, "-cp", System.getProperty("java.class.path"), E2eChild::class.java.name) + args

    /** Starts the child; [env] entries with a `null` value are removed from the environment. */
    fun start(
        env: Map<String, String?> = emptyMap(),
        vararg args: String,
    ): Process = start(command(*args), env)

    fun start(
        command: List<String>,
        env: Map<String, String?> = emptyMap(),
    ): Process {
        val builder = ProcessBuilder(command).redirectErrorStream(false)
        env.forEach { (key, value) ->
            if (value ==
                null
            ) {
                builder.environment().remove(key)
            } else {
                builder.environment()[key] = value
            }
        }
        return builder.start()
    }

    /** The child's result line (`OK …` / `ERR …`), or a description of how it failed. */
    fun result(
        process: Process,
        timeoutSeconds: Long = 60,
    ): String = RunningChild(process).result(timeoutSeconds)

    fun run(
        env: Map<String, String?> = emptyMap(),
        vararg args: String,
        timeoutSeconds: Long = 60,
    ): String = result(start(env, *args), timeoutSeconds)
}

/**
 * A private D-Bus session bus with no service directories: nothing is D-Bus activated, so the
 * user's own keyring daemon never starts on it. Optionally with a gnome-keyring of its own,
 * keeping its keyrings in a temporary `XDG_DATA_HOME`.
 */
internal class PrivateSessionBus private constructor(
    private val daemon: Process,
    val address: String,
    private val directory: File,
) : AutoCloseable {
    private val extra = mutableListOf<Process>()
    private var keyring: Process? = null

    /** What a child needs to use this bus instead of the user's. */
    val env: Map<String, String?>
        get() =
            mapOf(
                "DBUS_SESSION_BUS_ADDRESS" to address,
                "XDG_DATA_HOME" to File(directory, "data").path,
                "XDG_RUNTIME_DIR" to File(directory, "runtime").path,
                "GNOME_KEYRING_CONTROL" to null,
            )

    /**
     * Starts `gnome-keyring-daemon --components=secrets` on this bus. With [unlockPassword] the
     * login keyring is created and unlocked with it, as CI recipes do; without, every operation
     * that needs the keyring asks for a prompt that nobody can show on this bus.
     */
    fun startGnomeKeyring(unlockPassword: String?) {
        val args = mutableListOf("gnome-keyring-daemon", "--foreground", "--components=secrets")
        if (unlockPassword != null) args += "--unlock"
        val process =
            ProcessBuilder(args)
                .also { builder ->
                    env.forEach { (k, v) ->
                        if (v ==
                            null
                        ) {
                            builder.environment().remove(k)
                        } else {
                            builder.environment()[k] = v
                        }
                    }
                }.redirectErrorStream(true)
                .redirectOutput(File(directory, "gnome-keyring.log"))
                .start()
        if (unlockPassword != null) {
            process.outputStream.use { it.write(unlockPassword.toByteArray()) }
        }
        extra += process
        keyring = process
        // Owns org.freedesktop.secrets once it is ready.
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (owns("org.freedesktop.secrets")) return
            Thread.sleep(100)
        }
        error(
            "gnome-keyring-daemon did not take org.freedesktop.secrets: ${File(
                directory,
                "gnome-keyring.log",
            ).readText()}",
        )
    }

    /**
     * Starts `hanging_secret_service.py` (python3 + Gio) on this bus: a Secret Service whose
     * unlock prompts never complete.
     */
    fun startHangingSecretService(
        prompt: String = "hang",
        openSessionFailures: Int = 0,
    ) {
        val script = File(directory, "hanging_secret_service.py")
        script.writeBytes(
            PrivateSessionBus::class.java.getResourceAsStream("/e2e/hanging_secret_service.py")!!.readBytes(),
        )
        val process =
            ProcessBuilder("python3", script.path)
                .also { builder ->
                    env.forEach { (k, v) ->
                        if (v ==
                            null
                        ) {
                            builder.environment().remove(k)
                        } else {
                            builder.environment()[k] = v
                        }
                    }
                }.also { builder ->
                    builder.environment()["FAKE_PROMPT"] = prompt
                    builder.environment()["FAKE_OPEN_SESSION_FAILURES"] = "$openSessionFailures"
                }.redirectError(File(directory, "hanging-secret-service.log"))
                .start()
        extra += process
        val ready = process.inputStream.bufferedReader().readLine()
        check(ready == "READY") {
            "fake Secret Service did not start: ${File(directory, "hanging-secret-service.log").readText()}"
        }
    }

    /** SIGKILLs the gnome-keyring daemon and waits until it no longer owns the Secret Service name. */
    fun killGnomeKeyring() {
        keyring?.destroyForcibly()?.waitFor(10, TimeUnit.SECONDS)
        keyring = null
        val deadline = System.currentTimeMillis() + 10_000
        while (owns("org.freedesktop.secrets") && System.currentTimeMillis() < deadline) Thread.sleep(50)
    }

    /**
     * What libsecret (GLib's own Secret Service client, no code shared with ours) reads for
     * [service]: account to secret, in every collection.
     */
    fun libsecretDump(service: String): Map<String, ByteArray> {
        val script = File(directory, "libsecret_dump.py")
        if (!script.exists()) {
            script.writeBytes(PrivateSessionBus::class.java.getResourceAsStream("/e2e/libsecret_dump.py")!!.readBytes())
        }
        val encoder = java.util.Base64.getEncoder()
        val decoder = java.util.Base64.getDecoder()
        val process =
            ProcessBuilder("python3", script.path, encoder.encodeToString(service.toByteArray()))
                .also { builder ->
                    env.forEach { (k, v) ->
                        if (v ==
                            null
                        ) {
                            builder.environment().remove(k)
                        } else {
                            builder.environment()[k] = v
                        }
                    }
                }.redirectErrorStream(true)
                .start()
        val lines = process.inputStream.bufferedReader().readLines()
        check(process.waitFor(60, TimeUnit.SECONDS) && lines.lastOrNull()?.startsWith("END ") == true) {
            "libsecret_dump failed: ${lines.takeLast(10)}"
        }
        return lines
            .filter { it.startsWith("ITEM ") }
            .associate { line ->
                val (_, account, secret) = line.split(' ')
                String(decoder.decode(account)) to decoder.decode(secret)
            }
    }

    private fun owns(name: String): Boolean {
        val probe =
            ProcessBuilder(
                "gdbus",
                "call",
                "--address",
                address,
                "--dest",
                "org.freedesktop.DBus",
                "--object-path",
                "/org/freedesktop/DBus",
                "--method",
                "org.freedesktop.DBus.NameHasOwner",
                name,
            ).redirectErrorStream(true).start()
        val text = probe.inputStream.bufferedReader().readText()
        probe.waitFor(5, TimeUnit.SECONDS)
        return text.contains("true")
    }

    override fun close() {
        extra.forEach { it.destroy() }
        extra.forEach { it.waitFor(5, TimeUnit.SECONDS) }
        daemon.destroy()
        daemon.waitFor(5, TimeUnit.SECONDS)
        directory.deleteRecursively()
    }

    companion object {
        val isSupported: Boolean
            get() =
                System.getProperty("os.name").lowercase().contains("linux") &&
                    listOf("dbus-daemon", "gdbus").all { tool -> onPath(tool) }

        val hasGnomeKeyring: Boolean
            get() = onPath("gnome-keyring-daemon")

        val hasPythonGio: Boolean by lazy {
            onPath("python3") &&
                runCatching {
                    val probe =
                        ProcessBuilder(
                            "python3",
                            "-c",
                            "import gi; gi.require_version('Gio', '2.0'); from gi.repository import Gio",
                        ).redirectErrorStream(true)
                            .start()
                    probe.waitFor(10, TimeUnit.SECONDS) && probe.exitValue() == 0
                }.getOrDefault(false)
        }

        private fun onPath(tool: String): Boolean =
            System
                .getenv("PATH")
                .orEmpty()
                .split(File.pathSeparator)
                .any { File(it, tool).canExecute() }

        fun start(): PrivateSessionBus {
            val directory = Files.createTempDirectory("nucleus-secure-storage-bus").toFile()
            File(directory, "data").mkdirs()
            File(directory, "runtime").apply { mkdirs() }.setExecutable(true, true)
            val config = File(directory, "session.conf")
            config.writeText(
                """
                <!DOCTYPE busconfig PUBLIC "-//freedesktop//DTD D-Bus Bus Configuration 1.0//EN"
                 "http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">
                <busconfig>
                  <type>session</type>
                  <listen>unix:dir=${directory.path}</listen>
                  <auth>EXTERNAL</auth>
                  <policy context="default">
                    <allow send_destination="*" eavesdrop="true"/>
                    <allow eavesdrop="true"/>
                    <allow own="*"/>
                  </policy>
                </busconfig>
                """.trimIndent(),
            )
            val daemon =
                ProcessBuilder("dbus-daemon", "--config-file=${config.path}", "--nofork", "--print-address=1")
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            val address = daemon.inputStream.bufferedReader().readLine() ?: error("dbus-daemon printed no address")
            return PrivateSessionBus(daemon, address.trim(), directory)
        }
    }
}
