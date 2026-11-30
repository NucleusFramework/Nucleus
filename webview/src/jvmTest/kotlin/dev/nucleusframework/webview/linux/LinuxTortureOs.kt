package dev.nucleusframework.webview.linux

import dev.nucleusframework.webview.torture.Harness
import dev.nucleusframework.webview.torture.TortureOs
import dev.nucleusframework.webview.torture.check
import dev.nucleusframework.webview.torture.log
import dev.nucleusframework.webview.torture.waitFor
import java.io.File
import kotlin.math.abs
import kotlin.random.Random

/**
 * GTK side of the torture: real input through a uinput pointer (Wayland gives no client a way
 * to inject input or to know where its window is), WebKit processes, threads and descriptors.
 *
 * The pointer is absolute over the whole desktop, so [prepare] calibrates it against the
 * window: it sweeps a grid, records where Compose sees the pointer, and fits one line per axis.
 */
internal object LinuxTortureOs : TortureOs {
    private var device: Uinput? = null
    private var harness: Harness? = null

    // window px = a * abs + b, per axis.
    private var ax = 0.0
    private var bx = 0.0
    private var ay = 0.0
    private var by = 0.0

    override fun prepare(h: Harness) {
        harness = h
        Uinput.unavailableReason()?.let {
            check(false, "real input needs uinput: $it")
            return
        }
        val dev = Uinput.open()
        device = dev
        Runtime.getRuntime().addShutdownHook(Thread { runCatching { dev.close() } })
        Thread.sleep(1500) // the compositor picks the new device up
        calibrate(h, dev)
    }

    private fun sample(
        h: Harness,
        dev: Uinput,
        x: Int,
        y: Int,
    ): Pair<Int, Int>? {
        h.pointer = null
        dev.moveTo(x, y)
        waitFor(80) { h.pointer != null }
        return h.pointer
    }

    private fun calibrate(
        h: Harness,
        dev: Uinput,
    ) {
        val hits = mutableListOf<Pair<Pair<Int, Int>, Pair<Int, Int>>>()
        val steps = 12
        for (gy in 1 until steps) {
            for (gx in 1 until steps) {
                val x = Uinput.MAX * gx / steps
                val y = Uinput.MAX * gy / steps
                sample(h, dev, x, y)?.let { hits += (x to y) to it }
            }
        }
        // Denser points inside the window, from the coarse hits' range.
        if (hits.size >= 2) {
            val xs = hits.map { it.first.first }
            val ys = hits.map { it.first.second }
            val dense = 8
            for (i in 0..dense) {
                for (j in 0..dense) {
                    val x = xs.min() + (xs.max() - xs.min()) * i / dense
                    val y = ys.min() + (ys.max() - ys.min()) * j / dense
                    sample(h, dev, x, y)?.let { hits += (x to y) to it }
                }
            }
        }
        val okX = fit(hits.map { it.first.first.toDouble() to it.second.first.toDouble() })
        val okY = fit(hits.map { it.first.second.toDouble() to it.second.second.toDouble() })
        if (okX != null && okY != null) {
            ax = okX.first
            bx = okX.second
            ay = okY.first
            by = okY.second
        }
        log("uinput calibration: ${hits.size} hits, x = $ax*abs+$bx, y = $ay*abs+$by")
        check(okX != null && okY != null, "the uinput pointer reaches the window (${hits.size} hits)")
        // The fit must place the pointer where it says.
        val (tx, ty) = 300 to 300
        val got = sample(h, dev, ((tx - bx) / ax).toInt(), ((ty - by) / ay).toInt())
        check(
            got != null && abs(got.first - tx) <= 3 && abs(got.second - ty) <= 3,
            "the calibrated pointer lands where asked ($got, want $tx,$ty)",
        )
    }

    /** Least squares y = a x + b, or null with fewer than two distinct x. */
    private fun fit(points: List<Pair<Double, Double>>): Pair<Double, Double>? {
        if (points.map { it.first }.distinct().size < 2) return null
        val n = points.size
        val mx = points.sumOf { it.first } / n
        val my = points.sumOf { it.second } / n
        val sxx = points.sumOf { (it.first - mx) * (it.first - mx) }
        val sxy = points.sumOf { (it.first - mx) * (it.second - my) }
        val a = sxy / sxx
        return a to (my - a * mx)
    }

    private fun moveTo(
        x: Int,
        y: Int,
    ) {
        val dev = device ?: return
        dev.moveTo(((x - bx) / ax).toInt(), ((y - by) / ay).toInt())
    }

    override fun click(
        window: Long,
        x: Int,
        y: Int,
    ) = press(x, y, right = false)

    /** A right click at [x], [y] in window pixels. */
    fun rightClick(
        x: Int,
        y: Int,
    ) = press(x, y, right = true)

    private fun press(
        x: Int,
        y: Int,
        right: Boolean,
    ) {
        val dev = device ?: return
        // Two moves: the compositor sends no motion for a position the pointer already has.
        moveTo(x + 2, y + 2)
        Thread.sleep(30)
        moveTo(x, y)
        Thread.sleep(60)
        dev.button(true, right)
        Thread.sleep(40)
        dev.button(false, right)
    }

    /** Ctrl (+ Shift) + [key], or typing [text] when it is lowercase letters. */
    fun chord(vararg keys: Int) {
        device?.chord(*keys)
    }

    fun type(text: String) {
        for (c in text) {
            Uinput.LETTERS[c]?.let { device?.chord(it) }
            Thread.sleep(20)
        }
    }

    /** WebKit's network and web processes working for this JVM (its descendants). */
    override fun engineProcesses(): Int {
        val self = ProcessHandle.current().pid()
        return ProcessHandle
            .allProcesses()
            .filter { p ->
                generateSequence(p.parent().orElse(null)) { it.parent().orElse(null) }.any { it.pid() == self }
            }.filter { p ->
                val comm = runCatching { File("/proc/${p.pid()}/comm").readText().trim() }.getOrDefault("")
                comm.startsWith("WebKit")
            }.count()
            .toInt()
    }

    override fun resources(): Map<String, Int> =
        mapOf(
            "threads" to (File("/proc/self/task").list()?.size ?: 0),
            "file descriptors" to (File("/proc/self/fd").list()?.size ?: 0),
        )

    override val resourceSlack: Map<String, Int> = mapOf("threads" to 40, "file descriptors" to 60)

    // JavaScriptCore keeps strings UTF-16, and lone surrogates cross the UTF-8 hops escaped.
    override fun engineString(s: String): String = s

    override val scenarios: Map<String, (Harness, Random, Int) -> Unit> = linuxScenarios
}
