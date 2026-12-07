package dev.nucleusframework.systeminfo

import dev.nucleusframework.systeminfo.model.PowerCapability
import dev.nucleusframework.systeminfo.model.PowerEvent
import dev.nucleusframework.systeminfo.model.PowerSource
import dev.nucleusframework.systeminfo.model.PowerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.Test

/**
 * Seeded monkey over [PowerMonitor] with a fake native side: collectors of both flows come and go,
 * handlers register and close (some slow, some failing, some closing themselves or another one
 * while the OS waits), and the native side fires callbacks from other threads, for the running
 * generation and for stale ones, while all of that happens.
 *
 * Invariants, checked after every step:
 * - the native monitor runs exactly while a collector or a handler exists, and holds the delay
 *   locks exactly while handlers of that kind exist;
 * - a collector never sees a state or an event of a generation that was stale when fired, and
 *   every state it sees belongs to one generation (its own);
 * - a suspend / shutdown callback returns within its budget (plus scheduling slack), and a quick
 *   handler registered before it has run by then;
 * - nothing deadlocks: every step finishes within [STEP_TIMEOUT_MS].
 *
 * A failure names its seed: rerun one with `-Dnucleus.systeminfo.powerMonkeySeed=<n>`, sweep more
 * with `-Dnucleus.systeminfo.powerMonkeySeeds=<count>`.
 */
class PowerMonitorMonkeyTest {
    private class Fired(
        val generation: Long,
        val stale: Boolean,
    )

    private class FakeNative : PowerNative {
        @Volatile var running = false

        @Volatile var generation = 0L

        @Volatile var inhibitors = false to false
        val stopped = mutableSetOf<Long>()

        override fun start(generation: Long): Boolean {
            check(!running) { "started generation $generation while ${this.generation} runs" }
            running = true
            this.generation = generation
            inhibitors = false to false
            return true
        }

        override fun stop() {
            check(running) { "stopped while not running" }
            running = false
            synchronized(stopped) { stopped += generation }
        }

        override fun setInhibitors(
            suspend: Boolean,
            shutdown: Boolean,
        ) {
            check(running) { "inhibitors set while not running" }
            inhibitors = suspend to shutdown
        }
    }

    private class Run(
        val seed: Long,
    ) {
        val trace = mutableListOf<String>()

        fun fail(message: String): Nothing =
            kotlin.test.fail(
                "seed $seed: $message\n  " + trace.takeLast(40).joinToString("\n  "),
            )
    }

    @Test
    fun monkey() {
        val only = System.getProperty("nucleus.systeminfo.powerMonkeySeed")?.toLong()
        val count = System.getProperty("nucleus.systeminfo.powerMonkeySeeds")?.toLong() ?: SEEDS
        for (seed in only?.let { listOf(it) } ?: (0L until count)) runSeed(seed)
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private fun runSeed(seed: Long) {
        val run = Run(seed)
        val random = Random(seed)
        val native = FakeNative()
        val monitor = PowerMonitor(native) { null }
        val fired: MutableMap<Any, Fired> = Collections.synchronizedMap(IdentityHashMap())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val collectors = mutableListOf<Job>()
        val violations = Collections.synchronizedList(mutableListOf<String>())
        val suspendRegs = Collections.synchronizedList(mutableListOf<AutoCloseable>())
        val shutdownRegs = Collections.synchronizedList(mutableListOf<AutoCloseable>())
        // Per kind (0 suspend, 1 shutdown): open registrations with a quick handler, and its runs.
        val quick = listOf(identitySet(), identitySet())
        val quickRuns = listOf(AtomicInteger(), AtomicInteger())
        var serial = 0

        fun newState(): PowerState {
            serial++
            return PowerState(
                powerSource = PowerSource.entries[serial % 3],
                isBatteryLow = serial % 2 == 0,
                isLowPowerMode = null,
                isScreenLocked = null,
                isDisplayOn = null,
                thermalState = null,
                capabilities =
                    PowerCapability.entries.filterIndexedTo(
                        mutableSetOf(),
                    ) { i, _ -> serial shr i and 1 == 1 },
            )
        }

        fun launchStateCollector() =
            scope.launch {
                var seen: Long? = null
                monitor.stateChanges().collect { state ->
                    val origin = fired[state] ?: return@collect // the fallback, never fired here
                    if (origin.stale) violations += "a collector saw a stale state of generation ${origin.generation}"
                    if (seen != null && seen != origin.generation) {
                        violations += "a collector saw generations $seen and ${origin.generation}"
                    }
                    seen = origin.generation
                }
            }

        fun launchEventCollector() =
            scope.launch {
                monitor.eventChanges().collect { event ->
                    val origin = fired[event]
                    if (origin?.stale ==
                        true
                    ) {
                        violations += "a collector saw a stale event of generation ${origin.generation}"
                    }
                }
            }

        fun handler(
            what: Int,
            kind: Int,
        ): () -> Unit =
            when (kind) {
                0 -> { -> quickRuns[what].incrementAndGet() }
                1 -> { -> Thread.sleep(random.nextLong(50, 400)) }
                2 -> { -> error("failure on purpose") }
                else -> { -> Thread.sleep(1) }
            }

        // Fires a suspend / shutdown callback on a thread of its own, as the native monitor does.
        fun fireBlocking(
            shutdown: Boolean,
            budget: Long,
            generation: Long,
        ) {
            val what = if (shutdown) 1 else 0
            val before = quickRuns[what].get()
            val quickWanted = quick[what].isNotEmpty()
            val done = CountDownLatch(1)
            val started = System.nanoTime()
            thread(name = "fake-native-callback") {
                if (shutdown) monitor.onShuttingDown(generation, budget) else monitor.onSuspending(generation, budget)
                done.countDown()
            }
            if (!done.await(STEP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) run.fail("a blocking callback never returned")
            val took = (System.nanoTime() - started) / 1_000_000
            if (took > budget + SLACK_MS) run.fail("a callback with a $budget ms budget took $took ms")
            // The quick handlers registered before the call have run by the time it returns.
            if (quickWanted && budget >= QUICK_BUDGET_MS && quickRuns[what].get() == before) {
                run.fail("no quick handler ran before the callback returned")
            }
        }

        try {
            repeat(STEPS) { step ->
                val action = random.nextInt(14)
                run.trace += "step $step: action $action (gen ${native.generation}, running ${native.running})"
                runBlocking {
                    withTimeout(STEP_TIMEOUT_MS) {
                        when (action) {
                            0, 1 -> collectors += launchStateCollector()
                            2 -> collectors += launchEventCollector()
                            3 -> collectors.removeRandom(random)?.cancelAndJoin()
                            4 -> {
                                val kind = random.nextInt(4)
                                val reg = monitor.onBeforeSuspend(handler(0, kind))
                                suspendRegs += reg
                                if (kind == 0) quick[0] += reg
                            }
                            5 -> {
                                val kind = random.nextInt(4)
                                val reg = monitor.onBeforeShutdown(handler(1, kind))
                                shutdownRegs += reg
                                if (kind == 0) quick[1] += reg
                            }
                            6 -> suspendRegs.removeRandom(random)?.also { quick[0] -= it }?.close()
                            7 -> shutdownRegs.removeRandom(random)?.also { quick[1] -= it }?.close()
                            8 -> {
                                // A handler that closes itself while the OS waits for it.
                                var self: AutoCloseable? = null
                                self =
                                    monitor.onBeforeSuspend {
                                        self?.let { me ->
                                            suspendRegs -= me
                                            me.close()
                                        }
                                    }
                                suspendRegs += self
                            }
                            9 -> {
                                val state = newState()
                                fired[state] = Fired(native.generation, stale = !native.running)
                                val generation = native.generation
                                thread { monitor.onState(generation, state) }.join()
                            }
                            10 -> {
                                // A late callback of a generation that is over.
                                val stale = synchronized(native.stopped) { native.stopped.randomOrNull(random) }
                                if (stale != null) {
                                    val state = newState()
                                    fired[state] = Fired(stale, stale = true)
                                    val event = PowerEvent.Resumed(STALE_MARK + stale)
                                    fired[event] = Fired(stale, stale = true)
                                    thread {
                                        monitor.onState(stale, state)
                                        monitor.onEvent(stale, event)
                                        monitor.onSuspending(stale, 50)
                                    }.join()
                                }
                            }
                            11 ->
                                if (native.running) fireBlocking(false, random.nextLong(0, 600), native.generation)
                            12 ->
                                if (native.running) fireBlocking(true, random.nextLong(0, 600), native.generation)
                            else ->
                                if (native.running) {
                                    val event = PowerEvent.Resumed(random.nextLong(0, 1000))
                                    fired[event] = Fired(native.generation, stale = false)
                                    val generation = native.generation
                                    thread { monitor.onEvent(generation, event) }.join()
                                }
                        }
                    }
                }
                // Let cancelled collectors finish their release.
                awaitQuiet(native, collectors, suspendRegs, shutdownRegs, run)
                if (violations.isNotEmpty()) run.fail(violations.first())
            }
        } finally {
            suspendRegs.forEach(AutoCloseable::close)
            shutdownRegs.forEach(AutoCloseable::close)
            scope.cancel()
        }
        runBlocking { collectors.forEach { it.cancelAndJoin() } }
        if (violations.isNotEmpty()) run.fail(violations.first())
    }

    private fun identitySet(): MutableSet<AutoCloseable> =
        Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap<AutoCloseable, Boolean>()))

    private fun awaitQuiet(
        native: FakeNative,
        collectors: List<Job>,
        suspendRegs: List<AutoCloseable>,
        shutdownRegs: List<AutoCloseable>,
        run: Run,
    ) {
        val deadline = System.currentTimeMillis() + STEP_TIMEOUT_MS
        while (true) {
            val users = collectors.count { it.isActive } + suspendRegs.size + shutdownRegs.size
            val expectedInhibitors = suspendRegs.isNotEmpty() to shutdownRegs.isNotEmpty()
            val runningOk = native.running == (users > 0)
            val inhibitorsOk = !native.running || native.inhibitors == expectedInhibitors
            if (runningOk && inhibitorsOk) return
            if (System.currentTimeMillis() > deadline) {
                run.fail(
                    "users=$users running=${native.running} inhibitors=${native.inhibitors}, " +
                        "expected $expectedInhibitors",
                )
            }
            Thread.sleep(1)
        }
    }

    private fun <T> MutableList<T>.removeRandom(random: Random): T? =
        if (isEmpty()) null else removeAt(random.nextInt(size))

    private companion object {
        const val SEEDS = 25L
        const val STEPS = 120
        const val STEP_TIMEOUT_MS = 10_000L
        const val SLACK_MS = 250L
        const val QUICK_BUDGET_MS = 100L
        const val STALE_MARK = 777_000_000L
    }
}
