@file:Suppress("MatchingDeclarationName")

package dev.nucleusframework.desktop.application.dsl

/**
 * Target CPU instruction-set architecture passed to GraalVM `native-image` (the `-march` flag).
 */
public enum class NativeImageMarch(
    public val flag: String,
) {
    /** `-march=native`: optimize for the exact CPU of the build machine. */
    NATIVE("native"),

    /** `-march=compatibility`: lowest-common-denominator ISA baseline (`x86-64-v1` / `armv8-a`). */
    COMPATIBILITY("compatibility"),

    /** `-march=x86-64-v3`: AVX2 baseline for modern x86-64 CPUs. */
    X86_64_V3("x86-64-v3"),
}

/**
 * Optimization level passed to GraalVM `native-image` (the `-O*` flag).
 */
public enum class NativeImageOptimization(
    public val flag: String,
    public val requiresOracle: Boolean = false,
) {
    /** `-Ob`: quick build mode. Fastest compilation, minimal optimization — for local dev iteration. */
    QUICK_BUILD("-Ob"),

    /** `-O0`: no optimizations. */
    NONE("-O0"),

    /** `-O1`: basic optimizations. */
    LEVEL_1("-O1"),

    /** `-O2`: native-image's default — balanced optimization for speed. */
    LEVEL_2("-O2"),

    /** `-O3`: aggressive optimizations for peak runtime performance. Oracle GraalVM only. */
    LEVEL_3("-O3", requiresOracle = true),

    /** `-Os`: optimize for binary size. */
    SIZE("-Os"),
}
