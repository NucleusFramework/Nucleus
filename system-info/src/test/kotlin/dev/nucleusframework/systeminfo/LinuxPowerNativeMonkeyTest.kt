package dev.nucleusframework.systeminfo

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.fail

/**
 * Seeded monkey over the real Linux power monitor: one long-lived [PowerProbe] in `watch` mode
 * against the fake services of [PowerBusHarness], driven by random steps on both sides: handlers
 * registered and closed (slow, self-closing), collectors stopped and restarted, sleep and shutdown
 * episodes, logind restarts, battery / profile / lock changes, notification bursts, and inside a
 * sandbox (odd seeds) the portals' profile, lock and logout query.
 *
 * After every step, against a model of what the probe holds:
 * - logind sees exactly one delay lock of each kind a registered handler needs, and none while
 *   nothing uses the monitor;
 * - a collector sees `Suspending` / `Resumed` / `ShuttingDown` / `ShutdownCancelled` for each
 *   episode, and the portal's logout query is answered;
 * - a one-shot read gives the model's power source, battery level, saver and lock.
 * At the end, with everything closed: no monitor thread, no lock, no open portal object.
 *
 * Seeds: `-Dnucleus.systeminfo.powerNativeMonkeySeed=<n>` reruns one,
 * `-Dnucleus.systeminfo.powerNativeMonkeySeeds=<count>` sweeps more (default [DEFAULT_SEEDS]),
 * `-Dnucleus.systeminfo.powerNativeMonkeySteps=<n>` lengthens each run.
 */
class LinuxPowerNativeMonkeyTest {
    private class Model(
        val sandboxed: Boolean,
    ) {
        var suspendHandlers = 0
        var shutdownHandlers = 0
        var selfClosing = 0
        var collecting = true
        var battery = false
        var warning = 1
        var present = true
        var saver = false
        var locked = false

        // Inside a sandbox the lock comes from the portal's StateChanged, unknown after a restart.
        var lockKnown = !sandboxed
        var portalUp = false

        val running get() = collecting || suspendHandlers + shutdownHandlers + selfClosing > 0
        val wantsSleep get() = running && suspendHandlers + selfClosing > 0
        val wantsShutdown get() = running && shutdownHandlers > 0

        fun inhibitors() = "sleep=${if (wantsSleep) 1 else 0} shutdown=${if (wantsShutdown) 1 else 0}"

        fun expectedState(): Regex {
            val source = if (battery) "BATTERY" else "AC"
            val lock = if (lockKnown) "$locked" else "null"
            return Regex(
                "ONESHOT STATE $source batteryLow=${present && warning >= 3} saver=$saver locked=$lock caps=.*",
            )
        }
    }

    @Test
    fun `random steps keep the locks, the events and the state right`() {
        val single = System.getProperty("nucleus.systeminfo.powerNativeMonkeySeed")?.toLong()
        val count = System.getProperty("nucleus.systeminfo.powerNativeMonkeySeeds")?.toInt() ?: DEFAULT_SEEDS
        val steps = System.getProperty("nucleus.systeminfo.powerNativeMonkeySteps")?.toInt() ?: DEFAULT_STEPS
        val seeds = if (single != null) listOf(single) else (0 until count).map(Int::toLong)
        for (seed in seeds) {
            PowerBusHarness().use { harness ->
                if (!harness.start()) return
                run(harness, seed, steps)
            }
        }
    }

    // One `when` over every kind of step reads better than its branches spread over functions.
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private fun run(
        harness: PowerBusHarness,
        seed: Long,
        steps: Int,
    ) {
        val random = Random(seed)
        val model = Model(sandboxed = seed % 2 == 1L)
        val fake = harness.services(PowerBusHarness.ALL)
        val probe = harness.watch(sandboxed = model.sandboxed)
        val history = ArrayDeque<String>()

        fun context() = "seed=$seed, last steps: ${history.joinToString(" | ")}"

        fun step(name: String) {
            harness.mark("seed $seed: $name")
            history.addLast(name)
            if (history.size > HISTORY) history.removeFirst()
        }

        // [change] updates the model for [line]: whether the monitor (re)starts is read around it.
        fun probeCommand(
            line: String,
            change: () -> Unit,
        ) {
            val wasRunning = model.running
            change()
            probe.command(line)
            if (!wasRunning && model.running) restarted(model, fake)
        }

        fun expectEvent(pattern: String) {
            if (model.collecting) {
                probe.child.poll(Regex(pattern), EVENT_TIMEOUT_MS)
                    ?: fail("no /$pattern/ within $EVENT_TIMEOUT_MS ms. ${context()}; unread: ${probe.child.pending()}")
            }
        }

        if (model.sandboxed) awaitPortal(model, fake)
        try {
            repeat(steps) {
                // Lines nobody checks: state emissions and handler traces.
                probe.child.drain(Regex("STATE .*|HANDLER .*"))
                fake.child.drain(Regex("NOTE (inhibit|monitor|session-closed|request-closed) .*"))
                when (random.nextInt(16)) {
                    0, 1 -> {
                        val ms = random.nextLong(0, MAX_HANDLER_MS)
                        step("suspend handler $ms")
                        probeCommand("suspend $ms") { model.suspendHandlers++ }
                    }
                    2 -> {
                        val ms = random.nextLong(0, MAX_HANDLER_MS)
                        step("shutdown handler $ms")
                        probeCommand("shutdown $ms") { model.shutdownHandlers++ }
                    }
                    3 -> {
                        step("self-closing handler")
                        probeCommand("suspend-self-close") { model.selfClosing++ }
                    }
                    4 -> {
                        step("close handlers")
                        probeCommand("close") {
                            model.suspendHandlers = 0
                            model.shutdownHandlers = 0
                            model.selfClosing = 0
                        }
                    }
                    5 -> {
                        if (model.collecting) {
                            step("stop collectors")
                            probeCommand("stop") { model.collecting = false }
                        } else {
                            step("start collectors")
                            probeCommand("start") { model.collecting = true }
                        }
                    }
                    6, 7 -> {
                        step("sleep episode")
                        val held = model.inhibitors()
                        fake.command("sleep 1")
                        expectEvent("EVENT Suspending")
                        // The lock goes once the handlers ran (or at the budget): the machine sleeps.
                        val asleep = if (model.wantsShutdown) "sleep=0 shutdown=1" else "sleep=0 shutdown=0"
                        if (held != asleep) fake.awaitInhibitors(asleep, context = ::context)
                        val wasRunning = model.running
                        model.selfClosing = 0
                        // The last self-closing handler may have stopped the monitor during the sleep.
                        if (wasRunning && !model.running) restartedLater(model)
                        fake.command("sleep 0")
                        if (model.running) {
                            expectEvent("EVENT Resumed \\d+")
                            // "ok" means emitted, not handled: a handler registered by the next step
                            // would run in this episode if it were still queued. Signals of one
                            // connection are handled in order, so a state change sent after it
                            // and seen by [check] proves the episode is over.
                            model.battery = !model.battery
                            fake.command("battery ${if (model.battery) 1 else 0}")
                        }
                    }
                    8 -> {
                        step("shutdown episode")
                        fake.command("shutdown 1")
                        expectEvent("EVENT ShuttingDown")
                        fake.awaitInhibitors(
                            if (model.wantsSleep) "sleep=1 shutdown=0" else "sleep=0 shutdown=0",
                            context = ::context,
                        )
                        fake.command("shutdown 0")
                        expectEvent("EVENT ShutdownCancelled")
                    }
                    9 -> {
                        step("logind restart")
                        fake.command("drop org.freedesktop.login1")
                        fake.command("own org.freedesktop.login1")
                    }
                    10 -> {
                        model.battery = !model.battery
                        step("battery ${model.battery}")
                        fake.command("battery ${if (model.battery) 1 else 0}")
                    }
                    11 -> {
                        if (random.nextBoolean()) {
                            model.warning = random.nextInt(1, 6)
                            step("warning ${model.warning}")
                            fake.command("warning ${model.warning}")
                        } else {
                            model.present = !model.present
                            step("present ${model.present}")
                            fake.command("present ${if (model.present) 1 else 0}")
                        }
                    }
                    12 -> {
                        model.saver = !model.saver
                        step("saver ${model.saver}")
                        // Outside a sandbox the daemon counts; inside, the portal does: both change.
                        fake.command("profile ${if (model.saver) "power-saver" else "balanced"}")
                        fake.command("saver ${if (model.saver) 1 else 0}")
                    }
                    13 -> {
                        model.locked = !model.locked
                        step("locked ${model.locked}")
                        fake.command("locked ${if (model.locked) 1 else 0}")
                        if (model.sandboxed) {
                            fake.command("portal-state ${if (model.locked) 1 else 0} 1")
                            if (model.running && model.portalUp) model.lockKnown = true
                        }
                    }
                    14 -> {
                        step("burst")
                        fake.command("burst ${random.nextInt(1, 100)}")
                    }
                    else -> {
                        if (model.sandboxed && model.running && model.portalUp) {
                            step("logout query")
                            val lock = if (model.locked) 1 else 0
                            fake.command("portal-state $lock 2")
                            expectEvent("EVENT ShuttingDown")
                            // The portal waits for this answer before the session may end.
                            fake.child.await("NOTE query-end-response .*", EVENT_TIMEOUT_MS)
                            fake.command("portal-state $lock 1")
                            expectEvent("EVENT ShutdownCancelled")
                            model.lockKnown = true
                        } else {
                            step("state")
                        }
                    }
                }
                check(model, probe, fake, ::context)
            }
            // Everything closed: the monitor ends and leaves nothing behind.
            step("final close")
            model.suspendHandlers = 0
            model.shutdownHandlers = 0
            model.selfClosing = 0
            probe.command("close")
            if (model.collecting) probe.command("stop")
            model.collecting = false
            fake.awaitInhibitors("sleep=0 shutdown=0", context = ::context)
            awaitThreads(probe, ::context)
            val open = fake.value("portal-open")
            if (open != "requests=0 sessions=0") fail("portal objects left open: $open. ${context()}")
        } catch (e: AssertionError) {
            throw AssertionError("power monkey failed. ${context()}", e)
        }
    }

    // The monitor (re)started: inside a sandbox, wait for its portal session; the lock is unknown
    // until the portal's next StateChanged.
    private fun restarted(
        model: Model,
        fake: PowerBusHarness.Services,
    ) {
        if (!model.sandboxed) return
        model.lockKnown = false
        model.portalUp = false
        awaitPortal(model, fake)
    }

    private fun restartedLater(model: Model) {
        if (!model.sandboxed) return
        model.lockKnown = false
        model.portalUp = false
    }

    private fun awaitPortal(
        model: Model,
        fake: PowerBusHarness.Services,
    ) {
        fake.child.await("NOTE monitor .*", EVENT_TIMEOUT_MS)
        model.portalUp = true
    }

    private fun check(
        model: Model,
        probe: PowerBusHarness.Probe,
        fake: PowerBusHarness.Services,
        context: () -> String,
    ) {
        fake.awaitInhibitors(model.inhibitors(), context = context)
        if (!model.running) return
        // A one-shot read sees the running monitor's state once its notifications arrived.
        val expected = model.expectedState()
        val deadline = System.currentTimeMillis() + EVENT_TIMEOUT_MS
        var last: String
        while (true) {
            probe.child.send("state")
            last = probe.child.await("ONESHOT .*", PowerBusHarness.COMMAND_TIMEOUT_MS)
            probe.child.await("ack", PowerBusHarness.COMMAND_TIMEOUT_MS)
            if (expected.matches(last) || System.currentTimeMillis() > deadline) break
            Thread.sleep(PowerBusHarness.INHIBITOR_POLL_MS)
        }
        if (!expected.matches(last)) fail("state: expected /$expected/, actual <$last>. ${context()}")
    }

    private fun awaitThreads(
        probe: PowerBusHarness.Probe,
        context: () -> String,
    ) {
        val deadline = System.currentTimeMillis() + EVENT_TIMEOUT_MS
        var last: String
        while (true) {
            probe.child.send("threads")
            last = probe.child.await("THREADS .*", PowerBusHarness.COMMAND_TIMEOUT_MS)
            probe.child.await("ack", PowerBusHarness.COMMAND_TIMEOUT_MS)
            if (last == "THREADS 0" || System.currentTimeMillis() > deadline) break
            Thread.sleep(PowerBusHarness.INHIBITOR_POLL_MS)
        }
        if (last != "THREADS 0") fail("monitor threads left: $last. ${context()}")
    }

    private companion object {
        const val DEFAULT_SEEDS = 4
        const val DEFAULT_STEPS = 60
        const val MAX_HANDLER_MS = 60L
        const val EVENT_TIMEOUT_MS = 5_000L
        const val HISTORY = 12
    }
}
