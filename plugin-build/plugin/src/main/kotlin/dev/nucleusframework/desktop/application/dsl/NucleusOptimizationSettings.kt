package dev.nucleusframework.desktop.application.dsl

/**
 * Per-knob overrides for [JvmApplication.nucleusOptimization].
 *
 * `null` (the default) follows the master boolean. `true` / `false` force that
 * knob on or off, independently of the master and of the other knobs.
 *
 * Does not cover AOT ([JvmApplicationDistributions.enableAotCache]) or ProGuard.
 *
 * ```
 * nucleus.application {
 *     nucleusOptimization = true
 *     nucleusOptimization { idleGc = false }
 * }
 *
 * nucleus.application {
 *     nucleusOptimization { singleJar = true }
 * }
 * ```
 */
abstract class NucleusOptimizationSettings {
    /**
     * Serial GC when [JvmApplication.garbageCollector] is unset.
     * An explicit collector always wins.
     */
    var serialGc: Boolean? = null

    /**
     * `-Xms32m` and `-XX:MaxRAMPercentage=25`, unless already present in
     * [JvmApplication.jvmArgs].
     */
    var compactHeap: Boolean? = null

    /**
     * Flatten runtime JARs (or [ProguardSettings.joinOutputJars] when ProGuard
     * is on) so the jpackage image contains a single JAR.
     */
    var singleJar: Boolean? = null

    /**
     * Request a GC 3s after the last window loses focus, or immediately when a
     * window is minimized.
     */
    var idleGc: Boolean? = null

    /**
     * Package and run the app with the current OpenJDK feature release,
     * auto-downloaded and cached under `<gradle-user-home>/nucleus/jdk` like
     * the GraalVM toolchain. Intel macs and Windows ARM get BellSoft Liberica
     * JDK (Oracle dropped those ports). An explicit [JvmApplication.javaHome] always
     * wins. Does not change the Gradle compile JDK.
     */
    var lastJdk: Boolean? = null

    /**
     * Partial redraw on the Tao backend: a frame repaints and presents only
     * what changed since the previous one instead of the whole window. Patches
     * Compose's render layers at build time (a content version the runtime
     * reads to tell which layers changed) and turns the runtime on with
     * `-Dnucleus.tao.partialRedraw=true`. Off, Compose is not patched and
     * every frame repaints in full.
     */
    var partialRedraw: Boolean? = null

    /**
     * Linux: cap glibc's malloc arenas at 2 (`mallopt(M_ARENA_MAX, 2)`, first thing in
     * `nucleusApplication`). glibc creates up to 8 × cores of them and each keeps what it once
     * held, which leaves a many-threaded app with far more RSS than it uses. Carried by
     * `-Dnucleus.optimization.mallocArenaMax=2` (another value there wins, `0` disables it)
     * and baked into `nucleus-app.properties` for native images. A `MALLOC_ARENA_MAX` set
     * in the environment always wins. No effect on other platforms or off glibc.
     */
    var mallocArenas: Boolean? = null

    /**
     * **Prototype, opt-in only** (not turned on by the master boolean): link the runtime image
     * without `java.desktop` and `jdk.accessibility` (the AWT / Swing / Java2D module and its
     * accessibility bridge), keeping `java.datatransfer` and `java.xml`, which `java.desktop`
     * pulled in transitively. Only for Tao apps: Compose's AWT window, Swing, `java.awt.Font` and
     * `ImageIO` are gone. The plugin patches the libraries that touch AWT on a Tao app's normal paths
     * (Compose, Jewel) and `checkNoJavaDesktop` reports what still references it. See
     * `docs/internals/no-java-desktop.md`.
     */
    var noJavaDesktop: Boolean? = null

    /**
     * Store the app's JARs uncompressed in the jpackage image. A JAR deflates each entry on its
     * own, and the installer formats compress the whole image again (xz, LZMA, zstd…), which finds
     * almost nothing left in deflated data; stored, the class files reach that compressor in the
     * clear. Measured on Linux: the Lab's `.deb` −35 %, a Material 3 hello world's −19 % with
     * ProGuard and −33 % without. The price is disk space once installed (the JARs grow about
     * twofold), and the JVM no longer inflates classes when it loads them. Not worth it for a
     * `Zip` or a DMG whose own compression is no stronger than deflate.
     */
    var storedJars: Boolean? = null
}
