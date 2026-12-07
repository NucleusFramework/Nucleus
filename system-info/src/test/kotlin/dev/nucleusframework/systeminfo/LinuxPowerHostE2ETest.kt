package dev.nucleusframework.systeminfo

import dev.nucleusframework.core.runtime.Platform
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The Linux power monitor against this machine's own logind, UPower and power-profiles-daemon
 * (opt-in: `-Dnucleus.systeminfo.powerHostE2e=true`, Linux desktop session). Nothing here
 * suspends, locks or ends the session: the state read is compared with `busctl`, and the delay
 * locks with `systemd-inhibit --list`.
 *
 * `-Dnucleus.systeminfo.powerHostProfiles=true` also switches the power profile to power-saver
 * and back (restored even on failure): it changes a system setting for a few seconds.
 */
class LinuxPowerHostE2ETest {
    private val harness = PowerBusHarness()

    @AfterTest
    fun tearDown() = harness.close()

    private fun enabled(property: String = "nucleus.systeminfo.powerHostE2e"): Boolean =
        Platform.Current == Platform.Linux && System.getProperty(property).toBoolean()

    @Test
    fun `the state read matches what the services say`() {
        if (!enabled()) return
        val probe = harness.probe("oneshot", hostBuses = true)
        val line = probe.await("STATE .*", PowerBusHarness.COMMAND_TIMEOUT_MS)
        val onBattery =
            busctl("org.freedesktop.UPower", "/org/freedesktop/UPower", "org.freedesktop.UPower", "OnBattery")
        if (onBattery !=
            null
        ) {
            assertTrue(line.startsWith("STATE ${if (onBattery == "b true") "BATTERY" else "AC"} "), line)
        }
        val device = "/org/freedesktop/UPower/devices/DisplayDevice"
        val warning = busctl("org.freedesktop.UPower", device, "org.freedesktop.UPower.Device", "WarningLevel")
        val present = busctl("org.freedesktop.UPower", device, "org.freedesktop.UPower.Device", "IsPresent")
        if (warning != null && present != null) {
            val low = present == "b true" && warning.removePrefix("u ").toInt() >= LOW_WARNING_LEVEL
            assertTrue("batteryLow=$low " in line, line)
        }
        val profile =
            busctl(
                "org.freedesktop.UPower.PowerProfiles",
                "/org/freedesktop/UPower/PowerProfiles",
                "org.freedesktop.UPower.PowerProfiles",
                "ActiveProfile",
            )
        if (profile != null) assertTrue("saver=${profile == "s \"power-saver\""} " in line, line)
        val locked = sessionLockedHint()
        if (locked != null) assertTrue("locked=$locked " in line, "$line (loginctl LockedHint=$locked)")
        val delay =
            busctl(
                "org.freedesktop.login1",
                "/org/freedesktop/login1",
                "org.freedesktop.login1.Manager",
                "InhibitDelayMaxUSec",
            )
        if (delay != null) assertTrue("SUSPEND_HANDLERS" in line && "SHUTDOWN_HANDLERS" in line, line)
    }

    @Test
    fun `handlers hold a logind delay lock that systemd-inhibit lists, and closing drops it`() {
        if (!enabled()) return
        val probe = harness.watch(hostBuses = true)
        probe.child.await("STATE .*")
        val before = delayLocks()
        probe.command("suspend 0")
        probe.command("shutdown 0")
        awaitLocks { it - before == setOf("sleep", "shutdown") }
        probe.command("close")
        awaitLocks { (it - before).isEmpty() }
        probe.child.send("quit")
    }

    @Test
    fun `switching to power-saver and back is seen`() {
        if (!enabled("nucleus.systeminfo.powerHostProfiles")) return
        val original = run("powerprofilesctl", "get")?.trim() ?: return
        val probe = harness.watch(hostBuses = true)
        probe.child.await("STATE .*")
        try {
            run("powerprofilesctl", "set", "power-saver") ?: fail("powerprofilesctl set failed")
            probe.child.await("STATE .* saver=true .*")
        } finally {
            run("powerprofilesctl", "set", original)
        }
        if (original != "power-saver") probe.child.await("STATE .* saver=false .*")
    }

    // The `what` of every delay lock this test's probes hold, as `systemd-inhibit --list` shows it.
    private fun delayLocks(): Set<String> {
        val out = run("systemd-inhibit", "--list", "--no-pager", "--no-legend", "--mode=delay") ?: return emptySet()
        return out
            .lines()
            .filter { WHO in it }
            .mapNotNull { line ->
                listOf("sleep", "shutdown").firstOrNull { Regex("\\b$it\\b").containsMatchIn(line) }
            }.toSet()
    }

    private fun awaitLocks(condition: (Set<String>) -> Boolean) {
        val deadline = System.currentTimeMillis() + PowerBusHarness.COMMAND_TIMEOUT_MS
        var last = delayLocks()
        while (!condition(last) && System.currentTimeMillis() < deadline) {
            Thread.sleep(POLL_MS)
            last = delayLocks()
        }
        if (!condition(last)) fail("delay locks of $WHO: $last\n${run("systemd-inhibit", "--list", "--no-pager")}")
    }

    // LockedHint of the session the monitor watches: this process's own, else the user's display.
    private fun sessionLockedHint(): Boolean? {
        val session =
            System.getenv("XDG_SESSION_ID")
                ?: run(
                    "busctl",
                    "--system",
                    "get-property",
                    "org.freedesktop.login1",
                    "/org/freedesktop/login1/user/self",
                    "org.freedesktop.login1.User",
                    "Display",
                )?.let { Regex("\"([^\"]+)\"").find(it)?.groupValues?.get(1) }
                    ?.takeIf { it.isNotEmpty() }
                ?: return null
        val out = run("loginctl", "show-session", session, "-p", "LockedHint", "--value") ?: return null
        return out.trim() == "yes"
    }

    private fun busctl(
        service: String,
        path: String,
        iface: String,
        property: String,
    ): String? = run("busctl", "--system", "get-property", service, path, iface, property)?.trim()

    private fun run(vararg command: String): String? =
        runCatching {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            val out = process.inputStream.bufferedReader().readText()
            if (process.waitFor(PowerBusHarness.COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS) &&
                process.exitValue() == 0
            ) {
                out
            } else {
                null
            }
        }.getOrNull()

    private companion object {
        // The probe runs without NucleusApp metadata, so logind lists it under its main class.
        val WHO: String = PowerProbe::class.java.name
        const val LOW_WARNING_LEVEL = 3
        const val POLL_MS = 100L
    }
}
