package dev.nucleusframework.systeminfo

import dev.nucleusframework.core.runtime.Platform
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The Linux power monitor inside a real Flatpak sandbox, against the desktop's own portals and,
 * when granted, the host's logind and UPower (opt-in: `-Dnucleus.systeminfo.powerFlatpakE2e=true`,
 * a desktop session with `xdg-desktop-portal`, and `org.freedesktop.Platform//26.08` installed).
 *
 * The test assembles a throwaway app (`dev.nucleusframework.PowerE2E`: this JDK and the test
 * classpath copied into `/app`, no build step), installs it for the user from a temporary repo,
 * runs [PowerProbe] in it, and uninstalls it afterwards. Nothing suspends, locks or ends the
 * session. Sandbox detection is the real one (`/.flatpak-info`), not the test switch.
 *
 * - Flathub's default permissions: the system bus is out of reach, so the power source, battery
 *   and sleep / shutdown handlers are unavailable; the power-saver flag and the lock come from the
 *   portals.
 * - With `--system-talk-name=org.freedesktop.login1` and `org.freedesktop.UPower` (what an app adds
 *   to its `flathub { finishArgs }` for them): everything, and handlers hold a real logind delay
 *   lock that `systemd-inhibit --list` shows on the host.
 */
class LinuxPowerFlatpakE2ETest {
    @Test
    fun `inside a Flatpak the portals and the granted system services are read`() {
        if (Platform.Current != Platform.Linux ||
            !System.getProperty("nucleus.systeminfo.powerFlatpakE2e").toBoolean()
        ) {
            return
        }
        if (run("flatpak", "info", "--show-ref", RUNTIME) == null) fail("$RUNTIME is not installed")
        val work = Files.createTempDirectory("nucleus-power-flatpak").toFile()
        try {
            install(work)
            portalsOnly()
            withSystemServices()
        } finally {
            // -Dnucleus.systeminfo.powerFlatpakKeep=true leaves the app installed, to poke at it with
            // `flatpak run --command=sh dev.nucleusframework.PowerE2E`.
            if (System.getProperty("nucleus.systeminfo.powerFlatpakKeep").toBoolean()) return
            run("flatpak", "--user", "uninstall", "-y", "--noninteractive", APP_ID)
            run("flatpak", "--user", "remote-delete", "--force", REMOTE)
            deleteTree(work)
        }
    }

    private fun portalsOnly() {
        val line = oneshot()
        println("flatpak, portals only: $line")
        assertTrue(line.startsWith("STATE UNKNOWN batteryLow=null "), line)
        // The portal gives the lock only to a running Inhibit monitor (StateChanged): not to a one-shot read.
        assertEquals(setOf("LOW_POWER_MODE"), caps(line), line)
        // A watcher gets the portal's lock and leaves every portal object closed when it stops.
        PowerBusHarness().use { harness ->
            val probe = harness.Probe(harness.Child(flatpakRun("watch"), "flatpak-probe"))
            probe.child.await("COLLECTING", PowerBusHarness.COMMAND_TIMEOUT_MS)
            println("flatpak watch, portals only: ${probe.child.await("STATE .*", PowerBusHarness.COMMAND_TIMEOUT_MS)}")
            val locked = probe.child.poll(Regex("STATE .*SCREEN_LOCK.*"), PORTAL_STATE_MS)
            println("flatpak watch, after the portal's StateChanged: $locked")
            // GNOME's backend reports its state as soon as the monitor exists; others may wait for a change.
            if (System.getenv("XDG_CURRENT_DESKTOP").orEmpty().contains("GNOME")) {
                assertTrue(locked != null && "locked=null" !in locked && "SHUTDOWN_HANDLERS" in locked, "$locked")
            }
            probe.command("suspend 0")
            probe.command("close")
            probe.command("stop")
            probe.command("threads")
            probe.child.send("quit")
        }
    }

    private fun withSystemServices() {
        val grants = arrayOf("--system-talk-name=org.freedesktop.login1", "--system-talk-name=org.freedesktop.UPower")
        val line = oneshot(*grants)
        println("flatpak, logind + UPower granted: $line")
        val onBattery =
            run(
                "busctl",
                "--system",
                "get-property",
                "org.freedesktop.UPower",
                "/org/freedesktop/UPower",
                "org.freedesktop.UPower",
                "OnBattery",
            )?.trim()
        if (onBattery !=
            null
        ) {
            assertTrue(line.startsWith("STATE ${if (onBattery == "b true") "BATTERY" else "AC"} "), line)
        }
        val caps = caps(line)
        assertTrue(
            listOf("SUSPEND_HANDLERS", "SHUTDOWN_HANDLERS", "POWER_SOURCE", "LOW_POWER_MODE").all { it in caps },
            line,
        )
        PowerBusHarness().use { harness ->
            val probe = harness.Probe(harness.Child(flatpakRun("watch", *grants), "flatpak-probe"))
            probe.child.await("COLLECTING", PowerBusHarness.COMMAND_TIMEOUT_MS)
            probe.child.await("STATE .*", PowerBusHarness.COMMAND_TIMEOUT_MS)
            probe.command("suspend 0")
            probe.command("shutdown 0")
            awaitLocks(setOf("sleep", "shutdown"))
            probe.command("close")
            awaitLocks(emptySet())
            probe.child.send("quit")
        }
    }

    // --- The throwaway app ---------------------------------------------------------------------

    private fun install(work: File) {
        val app = File(work, "app")
        checkRun("flatpak", "build-init", app.path, APP_ID, PLATFORM, PLATFORM, BRANCH)
        val files = File(app, "files")
        copyResolved(File(System.getProperty("java.home")), File(files, "jdk"))
        deleteTree(File(files, "jdk/jmods"))
        val cp = File(files, "cp").apply { mkdirs() }
        val entries =
            System.getProperty("java.class.path").split(File.pathSeparator).filter { File(it).exists() }.mapIndexed {
                i,
                path,
                ->
                val source = File(path)
                val target = File(cp, "$i-${source.name}")
                copyResolved(source, target)
                "/app/cp/${target.name}"
            }
        File(files, "classpath").writeText(entries.joinToString(":"))
        File(files, "bin").mkdirs()
        File(files, "bin/probe").apply {
            val main = PowerProbe::class.java.name
            writeText("#!/bin/sh\nexec /app/jdk/bin/java -cp \"$(cat /app/classpath)\" $main \"$@\"\n")
            setExecutable(true)
        }
        // Flathub's defaults: no session-bus or system-bus access beyond the portals.
        checkRun("flatpak", "build-finish", app.path, "--command=probe")
        val repo = File(work, "repo")
        checkRun("flatpak", "build-export", repo.path, app.path, BRANCH)
        run("flatpak", "--user", "remote-delete", "--force", REMOTE)
        checkRun("flatpak", "--user", "remote-add", "--no-gpg-verify", REMOTE, repo.path)
        checkRun("flatpak", "--user", "install", "-y", "--noninteractive", "--reinstall", REMOTE, APP_ID)
    }

    // NEVER File.deleteRecursively() here: `flatpak build-init` makes `var/run -> /run`, and Kotlin's
    // walk follows directory symlinks, so it empties /run/user/<uid> (the session bus, Wayland and
    // PipeWire sockets: the desktop session is broken until the next login). `rm -rf` does not
    // follow them.
    private fun deleteTree(dir: File) {
        if (dir.exists()) checkRun("rm", "-rf", "--one-file-system", dir.path)
    }

    // Symlinks resolved (a distribution JDK links its conf into /etc, out of the sandbox's reach),
    // dangling ones (its src.zip) skipped; executable bits kept.
    private fun copyResolved(
        source: File,
        target: File,
    ) {
        if (!source.exists()) return
        if (source.isDirectory) {
            target.mkdirs()
            source.listFiles().orEmpty().forEach { copyResolved(it, File(target, it.name)) }
        } else {
            source.copyTo(target, overwrite = true)
            if (source.canExecute()) target.setExecutable(true)
        }
    }

    private fun flatpakRun(
        mode: String,
        vararg permissions: String,
    ): Process =
        ProcessBuilder(listOf("flatpak", "run", *permissions, APP_ID, mode))
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()

    private fun oneshot(vararg permissions: String): String {
        val process = flatpakRun("oneshot", *permissions)
        val out = process.inputStream.bufferedReader().readText()
        process.waitFor(PowerBusHarness.COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        return out.lines().firstOrNull { it.startsWith("STATE ") } ?: fail("no state from the sandbox: $out")
    }

    private fun caps(line: String): Set<String> = line.substringAfter("caps=").split(',').toSet()

    // The `what` of every delay lock the sandboxed probe holds, as the host's systemd-inhibit lists it.
    private fun awaitLocks(expected: Set<String>) {
        val deadline = System.currentTimeMillis() + PowerBusHarness.COMMAND_TIMEOUT_MS
        var last: Set<String>
        do {
            val out = run("systemd-inhibit", "--list", "--no-pager", "--no-legend", "--mode=delay").orEmpty()
            last =
                out
                    .lines()
                    .filter { APP_WHO in it }
                    .mapNotNull { line ->
                        listOf("sleep", "shutdown").firstOrNull { Regex("\\b$it\\b").containsMatchIn(line) }
                    }.toSet()
            if (last == expected) return
            Thread.sleep(POLL_MS)
        } while (System.currentTimeMillis() < deadline)
        fail(
            "delay locks of the sandboxed probe: $last, expected $expected\n${run(
                "systemd-inhibit",
                "--list",
                "--no-pager",
            )}",
        )
    }

    private fun checkRun(vararg command: String): String = run(*command) ?: fail("failed: ${command.joinToString(" ")}")

    private fun run(vararg command: String): String? =
        runCatching {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            val out = process.inputStream.bufferedReader().readText()
            val done = process.waitFor(BUILD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (done &&
                process.exitValue() == 0
            ) {
                out
            } else {
                null.also { System.err.println("${command.joinToString(" ")}: $out") }
            }
        }.getOrNull()

    private companion object {
        const val APP_ID = "dev.nucleusframework.PowerE2E"
        const val REMOTE = "nucleus-power-e2e"
        const val PLATFORM = "org.freedesktop.Platform"
        const val BRANCH = "26.08"
        const val RUNTIME = "$PLATFORM//$BRANCH"

        // The probe has no NucleusApp metadata: logind lists it under the main class name.
        val APP_WHO: String = PowerProbe::class.java.name
        const val POLL_MS = 100L
        const val PORTAL_STATE_MS = 5_000L
        const val BUILD_TIMEOUT_MS = 300_000L
    }
}
