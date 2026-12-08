package dev.nucleusframework.youtube.torture

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Torture of `YouTubePlayerSurface` against the real youtube.com, in a real Tao window and engine
 * (WebView2, WKWebView, WebKitGTK). Opt-in: `-PyoutubeTorture=true`, since it needs the network.
 *
 * Each scenario runs [YouTubeTortureMain][main] in its own JVM and fails with the checks it
 * reported. Oracles are read from the YouTube player itself (`getPlayerState`, `getCurrentTime`,
 * `getVolume`, … through the page's `snapshot()`), never from [dev.nucleusframework.youtube.YouTubePlayerState].
 * Seeds are printed; rerun one with `-PyoutubeSeed=<seed>`, scale the churn with
 * `-PyoutubeIterations=<n>`, run one scenario with `-PyoutubeScenario=<name> --tests '*YouTubeTortureTest*named*'`.
 * The child's whole output goes to `build/torture/youtube-<scenario>.log`.
 */
class YouTubeTortureTest {
    private val os = System.getProperty("os.name").orEmpty()
    private val enabled = System.getProperty("nucleus.youtube.torture") == "true"
    private val windows = os.startsWith("Windows")
    private val iterations = System.getProperty("nucleus.youtube.torture.iterations")?.toIntOrNull() ?: 12

    private fun seed(): Long = System.getProperty("nucleus.youtube.torture.seed")?.toLongOrNull() ?: System.nanoTime()

    private fun scenario(
        name: String,
        timeoutS: Long = 240,
        onlyWindows: Boolean = false,
    ) {
        if (!enabled || (onlyWindows && !windows)) return
        val seed = seed()
        println("[torture] YouTube $name seed=$seed")
        val java = File(File(System.getProperty("java.home"), "bin"), if (windows) "java.exe" else "java").path
        val process =
            ProcessBuilder(
                java,
                "-cp",
                System.getProperty("java.class.path"),
                "dev.nucleusframework.youtube.torture.YouTubeTortureMainKt",
                name,
                seed.toString(),
                iterations.toString(),
            ).redirectErrorStream(true).start()
        val lines = mutableListOf<String>()
        val reader = Thread { process.inputStream.bufferedReader().forEachLine { synchronized(lines) { lines += it } } }
        reader.start()
        val exited = process.waitFor(timeoutS, TimeUnit.SECONDS)
        if (!exited) process.destroyForcibly()
        reader.join(2000)
        val all = synchronized(lines) { lines.toList() }
        File("build/torture")
            .apply { mkdirs() }
            .resolve("youtube-$name.log")
            .writeText(all.joinToString(System.lineSeparator()))
        val checks = all.filter { it.startsWith("CHECK ") || it.startsWith("DONE") || it.startsWith("LOG ") }
        checks.forEach { println("[torture] $it") }
        // A message handler that threw is caught and logged by the JS bridge: never acceptable here.
        val thrown = all.filter { "threw" in it && "WebViewJsBridge" in it }
        val failed = checks.filter { it.startsWith("CHECK fail") } + thrown.take(10)
        if (!exited || failed.isNotEmpty() || checks.none { it.startsWith("DONE") }) {
            val tail = all.filterNot { it.startsWith("CHECK ok") }.takeLast(40)
            fail("YouTube $name (seed=$seed, exited=$exited):\n" + failed.ifEmpty { tail }.joinToString("\n"))
        }
        assertTrue(checks.any { it.startsWith("CHECK ok") }, "no check ran")
    }

    /** The scenario named by `-PyoutubeScenario`, for reruns and debugging. */
    @Test fun `named scenario`() {
        System
            .getProperty(
                "nucleus.youtube.torture.scenario",
            ).orEmpty()
            .takeIf { it.isNotEmpty() }
            ?.let { scenario(it) }
    }

    @Test fun `every control reaches the player and the state mirrors it`() = scenario("controls")

    @Test fun `calls made before the player is up are replayed`() = scenario("before-ready")

    @Test fun `a command storm settles on the last intent`() = scenario("storm")

    @Test fun `a surface leaving and coming back resumes the video`() = scenario("remount")

    @Test fun `changing options reloads the player and resumes`() = scenario("options")

    @Test fun `bad videos are reported and the next load clears the error`() = scenario("errors")

    @Test fun `the end of a video stops or loops`() = scenario("ended")

    @Test fun `players in one window are independent`() = scenario("multi")

    @Test fun `creating and disposing surfaces leaks nothing`() =
        scenario(
            "lifecycle",
            timeoutS =
                240L + iterations * 10,
        )

    @Test fun `the Compose overlay and the player both get their clicks`() = scenario("input", onlyWindows = true)
}
