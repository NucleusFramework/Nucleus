package dev.nucleusframework.webview.torture

import kotlin.random.Random

/** What the torture needs from the OS under test: real input, engine-independent oracles. */
internal interface TortureOs {
    /** Runs once the window is up, on the driver thread (e.g. bringing the app forward). */
    fun prepare(h: Harness) = Unit

    /** A left click at [x], [y] in window pixels (Compose's `positionInWindow`), delivered like real input. */
    fun click(
        window: Long,
        x: Int,
        y: Int,
    )

    /** Engine processes (WebView2 browser and renderers, WebKit content processes) working for this JVM. */
    fun engineProcesses(): Int

    /** OS resource counters of this process, by name, for the leak checks of `lifecycle`. */
    fun resources(): Map<String, Int>

    /** How much each of [resources] may grow over the churn of `lifecycle`. */
    val resourceSlack: Map<String, Int>

    /** Growth of [resources] the engine itself leaves per WebView created and released, on top of [resourceSlack]. */
    val resourceSlackPerView: Map<String, Int> get() = emptyMap()

    /** What the engine hands back when a page sends [s] (scripts, IPC, the JS bridge). */
    fun engineString(s: String): String

    /** Scenarios that only exist on this OS, by name. */
    val scenarios: Map<String, (h: Harness, random: Random, iterations: Int) -> Unit>
}
