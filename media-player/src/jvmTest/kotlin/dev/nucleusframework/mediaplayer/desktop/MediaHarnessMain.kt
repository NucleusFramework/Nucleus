package dev.nucleusframework.mediaplayer.desktop

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.VideoPlayerError
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.mediaplayer.conformance.Conformance
import dev.nucleusframework.mediaplayer.conformance.PlayerConformance
import dev.nucleusframework.mediaplayer.conformance.frameAt
import dev.nucleusframework.mediaplayer.conformance.frameIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.math.abs
import kotlin.random.Random
import kotlin.system.exitProcess

/**
 * Child JVM of [MediaPlayerDesktopSuite]: `conformance:<scenario>` runs one scenario of
 * [PlayerConformance] on the desktop engine; `torture:<scenario>` one of the desktop torture
 * scenarios below. Prints `CHECK ok|fail <what>`, `NOTE <text>` and finally `DONE failures=<n>`.
 */
fun main(args: Array<String>) {
    val mode = args[0]
    val seed = args.getOrNull(1)?.toLongOrNull() ?: 1L
    val iterations = args.getOrNull(2)?.toIntOrNull() ?: 30
    val fixtures = File(System.getProperty("nucleus.mediaplayer.fixtures") ?: "fixtures").absoluteFile
    val server = FixtureServer(fixtures)
    val h = DesktopHarness(fixtures, server)
    h.run {
        when {
            mode.startsWith("conformance:") -> conformance(mode.removePrefix("conformance:"))
            mode.startsWith("torture:") -> Torture(this, Random(seed), iterations).run(mode.removePrefix("torture:"))
            else -> error("unknown mode $mode")
        }
    }
    exitProcess(0)
}

private suspend fun DesktopHarness.conformance(name: String): Int {
    val scenario = PlayerConformance.scenarios.firstOrNull { it.name == name } ?: error("no scenario $name")
    val c = Conformance(this)
    return try {
        scenario.run(c)
        c.notes.forEach { println("NOTE $it") }
        c.metrics.forEach { println("METRIC $name $it") }
        println("CHECK ok $name")
        0
    } catch (e: AssertionError) {
        c.notes.forEach { println("NOTE $it") }
        c.metrics.forEach { println("METRIC $name $it") }
        println("CHECK fail $name: ${e.message}")
        1
    } finally {
        c.releaseAll()
    }
}

/** Desktop-only stress on top of the conformance: churn, threads, storms, leaks. */
private class Torture(
    val h: DesktopHarness,
    val random: Random,
    val iterations: Int,
) {
    var failures = 0

    fun check(
        ok: Boolean,
        what: String,
    ) {
        if (ok) println("CHECK ok $what") else println("CHECK fail $what").also { failures++ }
    }

    suspend fun run(name: String): Int {
        when (name) {
            "churn" -> churn()
            "threads" -> threads()
            "seek-storm" -> seekStorm()
            "open-storm" -> openStorm()
            "multi" -> multi()
            "dispose-from-callback" -> disposeFromCallback()
            "fullscreen" -> fullscreen()
            "http" -> http()
            "http-stall" -> httpStall()
            "file-uri-forms" -> fileUriForms()
            "exit-live" -> exitLive()
            "wmv" -> wmv()
            "blur" -> blur()
            "content-scale-clip" -> contentScaleClip()
            else -> error("no torture scenario $name")
        }
        return failures
    }

    private val fixtures =
        listOf("colors-6s.mp4", "portrait-2s.mp4", "video-only-3s.mp4", "audio-only-3s.m4a", "long-60s.mp4")

    private suspend fun awaitTrue(
        timeoutMs: Long,
        condition: suspend () -> Boolean,
    ): Boolean = withTimeoutOrNull(timeoutMs) { while (!condition()) delay(30) } != null

    private suspend fun open(
        fixture: String,
        initial: InitialPlayerState = InitialPlayerState.PLAY,
    ): VideoPlayerState {
        val p = h.createPlayer()
        p.openUri(h.fixtureUri(fixture), initial)
        awaitTrue(15_000) { p.hasMedia || p.error != null }
        return p
    }

    private fun liveSessions(): Int = liveNativeMediaSessions()

    // -- Scenarios --

    /**
     * Players created, opened, driven and released at random: nothing leaks, nothing is lost.
     * The first quarter warms Media Foundation up (thread pools, the HTTP stack, codec DLLs);
     * the leak check is the growth over the rest, which must stay flat.
     */
    private suspend fun churn() {
        val warmup = maxOf(10, iterations / 4)
        var baseline: Resources? = null
        repeat(iterations + warmup) { i ->
            if (i == warmup) {
                check(awaitTrue(10_000) { liveSessions() == 0 }, "warm-up sessions released")
                System.gc()
                delay(1_000)
                baseline = Resources.snapshot()
            }
            val p = h.createPlayer()
            val fixture = fixtures[random.nextInt(fixtures.size)]
            p.openUri(if (random.nextBoolean()) h.fixtureUri(fixture) else h.httpUri(fixture))
            repeat(random.nextInt(6)) {
                delay(random.nextLong(0, 200))
                when (random.nextInt(5)) {
                    0 -> p.play()
                    1 -> p.pause()
                    2 -> p.seekTo(random.nextFloat() * 1000f)
                    3 -> p.volume = random.nextFloat()
                    else -> p.playbackSpeed = 0.5f + random.nextFloat()
                }
            }
            if (random.nextInt(4) == 0) awaitTrue(5_000) { p.hasMedia || p.error != null }
            h.release(p)
            if (i % 10 ==
                9
            ) {
                println("NOTE churn ${i + 1}/${iterations + warmup} ${Resources.snapshot()} live=${liveSessions()}")
            }
        }
        check(awaitTrue(10_000) { liveSessions() == 0 }, "every native session released (live=${liveSessions()})")
        System.gc()
        delay(2_000)
        val before = baseline!!
        val after = Resources.snapshot()
        println("NOTE resources after warm-up=$before at the end=$after over $iterations sessions")
        check(after.handles - before.handles < 40 + iterations, "handles grew by ${after.handles - before.handles}")
        check(after.gdi - before.gdi < 10, "GDI objects grew by ${after.gdi - before.gdi}")
        check(after.threads - before.threads < 8, "threads grew by ${after.threads - before.threads}")
    }

    /** The API is safe from any thread at once, and the player still obeys afterwards. */
    private suspend fun threads() {
        val p = open("long-60s.mp4")
        val workers =
            (0 until 8).map { w ->
                Thread {
                    val r = Random(random.nextLong() + w)
                    repeat(iterations * 10) {
                        when (r.nextInt(7)) {
                            0 -> p.play()
                            1 -> p.pause()
                            2 -> p.seekTo(r.nextFloat() * 1000f)
                            3 -> p.volume = r.nextFloat()
                            4 -> p.playbackSpeed = 0.25f + r.nextFloat() * 1.75f
                            5 -> p.stop()
                            else -> p.loop = r.nextBoolean()
                        }
                    }
                }.apply { start() }
            }
        withContext(Dispatchers.IO) { workers.forEach { it.join() } }
        check(p.error == null, "no error from concurrent calls (${p.error})")
        p.playbackSpeed = 1f
        p.seekTo(500f)
        p.play()
        check(awaitTrue(5_000) { abs(p.currentTime - 30.0) < 1.5 }, "a final seek still lands (${p.currentTime})")
        val t = p.currentTime
        check(awaitTrue(3_000) { p.currentTime > t + 0.5 }, "and playback still advances")
        p.pause()
        delay(500)
        val held = p.currentTime
        delay(700)
        check(abs(p.currentTime - held) < 0.1, "and pause still holds")
        h.release(p)
    }

    /** Hundreds of seeks while playing; the last one wins and its frame is shown. */
    private suspend fun seekStorm() {
        val p = open("colors-6s.mp4")
        repeat(iterations * 10) {
            p.seekTo(random.nextFloat() * 1000f)
            if (random.nextInt(10) == 0) delay(random.nextLong(1, 30))
        }
        p.pause()
        p.seekTo((3.5 / p.duration * 1000).toFloat())
        check(
            awaitTrue(5_000) { abs(p.currentTime - 3.5) < 0.0015 },
            "the last seek wins, exactly (at ${p.currentTime})",
        )
        check(
            awaitTrue(3_000) { frame(p) == frameAt(3.5) },
            "its exact frame is shown (${frame(p)} vs ${frameAt(3.5)})",
        )
        h.release(p)
    }

    /** Rapid reopens: only the last source survives, one native session left. */
    private suspend fun openStorm() {
        val p = h.createPlayer()
        repeat(iterations * 3) { p.openUri(h.fixtureUri(fixtures[random.nextInt(fixtures.size)])) }
        p.openUri(h.fixtureUri("portrait-2s.mp4"), InitialPlayerState.PAUSE)
        check(awaitTrue(15_000) { p.hasMedia }, "the last source opens")
        delay(1_000)
        check(
            p.metadata.width == 240 && p.metadata.height == 320,
            "and it is the last one (${p.metadata.width}x${p.metadata.height})",
        )
        check(p.error == null, "no error (${p.error})")
        check(liveSessions() == 1, "one native session left (${liveSessions()})")
        h.release(p)
    }

    /** Several players in one window each show their own frame. */
    private suspend fun multi() {
        val players =
            (0 until 6).map { i ->
                open("long-60s.mp4", InitialPlayerState.PAUSE).also { p ->
                    p.seekTo(((i * 7 + 0.5) / 60.0 * 1000).toFloat())
                }
            }
        players.forEachIndexed { i, p ->
            val expected = frameAt(i * 7 + 0.5)
            check(awaitTrue(5_000) { frame(p) == expected }, "player $i shows its frame $expected (shows ${frame(p)})")
        }
        players.forEach { it.play() }
        delay(2_000)
        players.forEachIndexed {
            i,
            p,
            ->
            check(p.isPlaying && p.currentTime > i * 7 + 1.0, "player $i plays on its own (${p.currentTime})")
        }
        players.forEach { h.release(it) }
        check(awaitTrue(10_000) { liveSessions() == 0 }, "all released")
    }

    /** Releasing a player from its own callbacks neither deadlocks nor crashes. */
    private suspend fun disposeFromCallback() {
        repeat(5) {
            val p = open("portrait-2s.mp4")
            val done = java.util.concurrent.CountDownLatch(1)
            p.onPlaybackEnded = {
                runBlocking { h.release(p) }
                done.countDown()
            }
            check(
                withContext(Dispatchers.IO) {
                    done.await(10, java.util.concurrent.TimeUnit.SECONDS)
                },
                "released from onPlaybackEnded",
            )
            val q = open("portrait-2s.mp4")
            q.loop = true
            val restarted = java.util.concurrent.CountDownLatch(1)
            q.onRestart = {
                q.dispose()
                restarted.countDown()
            }
            check(
                withContext(Dispatchers.IO) {
                    restarted.await(10, java.util.concurrent.TimeUnit.SECONDS)
                },
                "disposed from onRestart",
            )
            h.release(q)
        }
        check(awaitTrue(10_000) { liveSessions() == 0 }, "nothing left (${liveSessions()})")
    }

    /** Fullscreen toggled in a storm: playback goes on, the fullscreen window goes away. */
    private suspend fun fullscreen() {
        val p = open("long-60s.mp4")
        repeat(iterations) {
            p.isFullscreen = !p.isFullscreen
            delay(random.nextLong(20, 400))
        }
        p.isFullscreen = false
        delay(1_500)
        check(p.isPlaying && p.error == null, "still playing (${p.error})")
        val t = p.currentTime
        check(awaitTrue(3_000) { p.currentTime > t + 0.5 }, "and advancing")
        p.pause()
        delay(500)
        val expected = frameAt(p.currentTime)
        check(
            awaitTrue(3_000) { frame(p)?.let { abs(it - expected) <= 1 } == true },
            "the slot shows the video again (frame ${frame(p)}, paused at frame $expected)",
        )
        h.release(p)
    }

    /** The same media over HTTP (ranges) plays, seeks and ends like a file. */
    private suspend fun http() {
        val p = h.createPlayer()
        p.openUri(h.httpUri("colors-6s.mp4"))
        check(awaitTrue(15_000) { p.hasMedia }, "opens over HTTP (${p.error})")
        check(abs(p.duration - 6.0) < 0.15, "duration ${p.duration}")
        p.seekTo((4.5 / 6.0 * 1000).toFloat())
        check(awaitTrue(5_000) { p.currentTime in 4.4..5.8 }, "seeks over HTTP (${p.currentTime})")
        var ended = 0
        p.onPlaybackEnded = { ended++ }
        check(awaitTrue(8_000) { ended == 1 }, "ends over HTTP")
        h.release(p)
    }

    /** A source that stops sending: loading shows, and releasing does not wait for the network. */
    private suspend fun httpStall() {
        h.httpStall(64 * 1024)
        val p = h.createPlayer()
        p.openUri(h.httpUri("long-60s.mp4"))
        delay(3_000)
        check(p.isLoading || p.hasMedia, "loading or playing what arrived (loading=${p.isLoading} error=${p.error})")
        val start = System.nanoTime()
        h.release(p)
        val ms = (System.nanoTime() - start) / 1_000_000
        check(awaitTrue(5_000) { liveSessions() == 0 }, "released while the network stalls (${liveSessions()})")
        check(ms < 3_000, "release returned in ${ms}ms")
        h.httpStall(Long.MAX_VALUE)
    }

    /** Paths, `file:` URIs in their three shapes, spaces and non-ASCII characters all open. */
    private suspend fun fileUriForms() {
        val dir =
            File(
                System.getProperty("java.io.tmpdir"),
                "nucleus media é 空 ${System.nanoTime()}",
            ).apply { mkdirs() }
        val copy = File(dir, "clip été.mp4")
        File(h.fixtureUri("colors-6s.mp4")).copyTo(copy)
        val forms =
            listOf(
                copy.absolutePath,
                copy.toURI().toString(),
                "file://" + copy.toURI().rawPath,
                "file:///" + copy.absolutePath.replace('\\', '/').trimStart('/'),
            )
        for (form in forms) {
            val p = h.createPlayer()
            p.openUri(form, InitialPlayerState.PAUSE)
            check(awaitTrue(10_000) { p.hasMedia || p.error != null } && p.hasMedia, "opens $form (${p.error})")
            h.release(p)
        }
        dir.deleteRecursively()
    }

    /**
     * Windows Media plays on Windows (ComposeMediaPlayer#254) and on Linux (GStreamer's ASF demuxer
     * and gst-libav's WMV decoder), frame-exact like MP4. AVFoundation has no WMV decoder: there
     * it must fail as a format it does not know, and nothing else; so must a Linux without
     * gst-libav, as a codec it cannot decode.
     */
    private suspend fun wmv() {
        if (Platform.Current == Platform.MacOS) {
            val p = open("colors-2s.wmv", InitialPlayerState.PAUSE)
            check(!p.hasMedia && p.error != null, "a WMV is refused with an error (${p.error})")
            println("NOTE SKIP WMV playback (not on macOS), refused with ${p.error}")
            h.release(p)
            return
        }
        val p = open("colors-2s.wmv", InitialPlayerState.PAUSE)
        if (Platform.Current == Platform.Linux && p.error is VideoPlayerError.CodecError) {
            println("NOTE SKIP WMV playback (no WMV decoder: gst-libav is not installed), refused with ${p.error}")
            h.release(p)
            return
        }
        check(p.hasMedia && p.error == null, "a WMV opens (${p.error})")
        check(
            p.metadata.width == 320 && p.metadata.height == 240,
            "its size (${p.metadata.width}x${p.metadata.height})",
        )
        p.seekTo((1.5 / p.duration * 1000).toFloat())
        check(
            awaitTrue(5_000) { frame(p) == frameAt(1.5) },
            "seeks to the exact frame (${frame(p)} vs ${frameAt(1.5)})",
        )
        var ended = 0
        p.onPlaybackEnded = { ended++ }
        p.play()
        check(awaitTrue(5_000) { ended == 1 }, "and plays to the end")
        h.release(p)
    }

    /** A blur over the surface blurs the video, it does not turn it white (ComposeMediaPlayer#151). */
    private suspend fun blur() {
        val p = open("colors-6s.mp4", InitialPlayerState.PAUSE)
        p.seekTo((2.5 / p.duration * 1000).toFloat()) // blue
        check(awaitTrue(5_000) { frame(p) == frameAt(2.5) }, "blue frame shown")
        withContext(Dispatchers.Main) { h.slotOf(p)?.blur = true }
        delay(500)
        val c = h.displayedVideo(p)?.pixel(0.5f, 0.375f) ?: -1
        check(
            dev.nucleusframework.mediaplayer.conformance
                .segmentOf(c) == 2,
            "blurred, the centre is still blue (#${c.toString(16)})",
        )
        h.release(p)
    }

    /** ContentScale.Crop never draws outside the surface (ComposeMediaPlayer#49). */
    private suspend fun contentScaleClip() {
        val p = open("portrait-2s.mp4", InitialPlayerState.PAUSE) // cyan, portrait in a landscape slot
        withContext(Dispatchers.Main) { h.slotOf(p)?.contentScale = androidx.compose.ui.layout.ContentScale.Crop }
        delay(500)
        val outside = h.pixelAroundSlot(p)
        check(
            outside.isNotEmpty() &&
                outside.all {
                    it == 0x808080
                },
            "nothing drawn outside the slot (${outside.map { it.toString(16) }})",
        )
        h.release(p)
    }

    /** The JVM exits with players still playing, promptly. */
    private suspend fun exitLive() {
        repeat(3) { open(fixtures[it]) }
        delay(1_500)
        println("NOTE exiting with ${liveSessions()} live sessions")
        h.exitApplication()
        delay(15_000)
        check(false, "the application did not exit")
    }

    private suspend fun frame(p: VideoPlayerState): Int? = h.displayedVideo(p)?.frameIndex()
}

/** OS resource counters of this process, for the leak checks. */
private data class Resources(
    val handles: Int,
    val gdi: Int,
    val threads: Int,
) {
    companion object {
        private interface Kernel32 : StdCallLibrary {
            fun GetCurrentProcess(): Pointer

            fun GetProcessHandleCount(
                process: Pointer,
                count: IntByReference,
            ): Boolean
        }

        private interface User32 : StdCallLibrary {
            fun GetGuiResources(
                process: Pointer,
                flags: Int,
            ): Int
        }

        private val k32 by lazy { Native.load("kernel32", Kernel32::class.java, W32APIOptions.DEFAULT_OPTIONS) }
        private val u32 by lazy { Native.load("user32", User32::class.java, W32APIOptions.DEFAULT_OPTIONS) }

        fun snapshot(): Resources {
            val threads = Thread.getAllStackTraces().size
            // macOS: open file descriptors stand for the handles (IOSurfaces and Mach ports are not
            // counted there; the native session counter is).
            if (Platform.Current == Platform.MacOS) return Resources(File("/dev/fd").list()?.size ?: 0, 0, threads)
            // Linux: open descriptors (DMA-BUFs, sockets, the render node) and every OS thread,
            // GStreamer's streaming and bus threads included, not only the JVM's.
            if (Platform.Current == Platform.Linux) {
                return Resources(
                    File("/proc/self/fd").list()?.size ?: 0,
                    0,
                    File("/proc/self/task").list()?.size ?: threads,
                )
            }
            if (Platform.Current != Platform.Windows) return Resources(0, 0, threads)
            val proc = k32.GetCurrentProcess()
            val count = IntByReference()
            k32.GetProcessHandleCount(proc, count)
            return Resources(count.value, u32.GetGuiResources(proc, 0), threads)
        }
    }
}
