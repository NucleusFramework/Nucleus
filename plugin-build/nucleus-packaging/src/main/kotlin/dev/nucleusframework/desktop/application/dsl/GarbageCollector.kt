package dev.nucleusframework.desktop.application.dsl

/**
 * HotSpot garbage collector used by the JVM distribution.
 *
 * The flags are prepended to the launcher's JVM arguments (and to the `run` task), so an explicit
 * `-XX:+Use…GC` still wins — HotSpot honors the last collector flag.
 * Leave `garbageCollector` unset to keep the JDK's own ergonomics-based choice.
 */
public enum class GarbageCollector(
    public val jvmArgs: List<String>,
) {
    /** `-XX:+UseSerialGC`: single-threaded, stop-the-world. Smallest footprint and fastest startup. */
    SERIAL(listOf("-XX:+UseSerialGC")),

    /** `-XX:+UseParallelGC`: multi-threaded, stop-the-world, throughput-oriented. */
    PARALLEL(listOf("-XX:+UseParallelGC")),

    /** `-XX:+UseG1GC`: HotSpot's default on desktop-class machines. */
    G1(listOf("-XX:+UseG1GC")),

    /** `-XX:+UseZGC`: fully concurrent, sub-millisecond pauses regardless of heap size. */
    Z(listOf("-XX:+UseZGC")),

    /** `-XX:+UseShenandoahGC`: concurrent low-pause collector (absent from Oracle JDK builds). */
    SHENANDOAH(listOf("-XX:+UseShenandoahGC")),

    /** `-XX:+UseEpsilonGC` (experimental): allocates and never reclaims (for benchmarks only). */
    EPSILON(listOf("-XX:+UnlockExperimentalVMOptions", "-XX:+UseEpsilonGC")),
}
