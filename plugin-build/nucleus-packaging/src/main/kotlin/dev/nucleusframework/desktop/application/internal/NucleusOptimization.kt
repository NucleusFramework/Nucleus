@file:Suppress("MatchingDeclarationName")

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.GarbageCollector
import dev.nucleusframework.packaging.InternalNucleusPackagingApi

internal const val OPTIMIZED_XMS: String = "-Xms32m"
internal const val OPTIMIZED_MAX_RAM_PERCENTAGE: String = "-XX:MaxRAMPercentage=25"

/**
 * Runtime flag read by `nucleus-application` to arm idle GC. Keep in sync with `NucleusOptimization`.
 * Also baked into `nucleus-app.properties` as [NUCLEUS_IDLE_GC_RESOURCE_KEY], since a native image
 * has no launcher `.cfg` to carry the `-D`.
 */
internal const val NUCLEUS_IDLE_GC_PROPERTY: String = "nucleus.optimization.idleGc"
internal const val OPTIMIZED_IDLE_GC_FLAG: String = "-D$NUCLEUS_IDLE_GC_PROPERTY=true"
internal const val NUCLEUS_IDLE_GC_RESOURCE_KEY: String = "optimization.idleGc"

/**
 * Runtime flag read by `window-runtime` (`PartialRedraw`) to turn partial redraw on.
 * Also baked into `nucleus-app.properties` as [NUCLEUS_PARTIAL_REDRAW_RESOURCE_KEY], for
 * native images.
 */
internal const val NUCLEUS_PARTIAL_REDRAW_PROPERTY: String = "nucleus.tao.partialRedraw"
internal const val OPTIMIZED_PARTIAL_REDRAW_FLAG: String = "-D$NUCLEUS_PARTIAL_REDRAW_PROPERTY=true"
internal const val NUCLEUS_PARTIAL_REDRAW_RESOURCE_KEY: String = "optimization.partialRedraw"

/**
 * Runtime flag read by `linux-hidpi` (`capLinuxMallocArenas`) to cap glibc's malloc arenas.
 * Also baked into `nucleus-app.properties` as [NUCLEUS_MALLOC_ARENA_MAX_RESOURCE_KEY], for
 * native images.
 */
internal const val NUCLEUS_MALLOC_ARENA_MAX_PROPERTY: String = "nucleus.optimization.mallocArenaMax"
internal const val OPTIMIZED_MALLOC_ARENA_MAX: Int = 2
internal const val OPTIMIZED_MALLOC_ARENA_MAX_FLAG: String =
    "-D$NUCLEUS_MALLOC_ARENA_MAX_PROPERTY=$OPTIMIZED_MALLOC_ARENA_MAX"
internal const val NUCLEUS_MALLOC_ARENA_MAX_RESOURCE_KEY: String = "optimization.mallocArenaMax"

/** Resolved effective booleans for the Nucleus optimization pack. */
@InternalNucleusPackagingApi
public data class EffectiveOptimizations(
    public val serialGc: Boolean,
    public val compactHeap: Boolean,
    public val singleJar: Boolean,
    public val idleGc: Boolean,
    public val lastJdk: Boolean,
    public val partialRedraw: Boolean,
    public val mallocArenas: Boolean,
)

/**
 * Resolves [GarbageCollector] + JVM flags from [opt] without clobbering an explicit collector
 * or explicit `-Xms` / `-XX:MaxRAMPercentage` / `-D` flags already in [explicitJvmArgs].
 */
@InternalNucleusPackagingApi
public object NucleusOptimization {
    /** Resolves effective per-knob flags from the master switch and optional overrides. */
    @Suppress("LongParameterList")
    public fun resolve(
        master: Boolean,
        serialGc: Boolean? = null,
        compactHeap: Boolean? = null,
        singleJar: Boolean? = null,
        idleGc: Boolean? = null,
        lastJdk: Boolean? = null,
        partialRedraw: Boolean? = null,
        mallocArenas: Boolean? = null,
    ): EffectiveOptimizations =
        EffectiveOptimizations(
            serialGc = serialGc ?: master,
            compactHeap = compactHeap ?: master,
            singleJar = singleJar ?: master,
            idleGc = idleGc ?: master,
            lastJdk = lastJdk ?: master,
            partialRedraw = partialRedraw ?: master,
            mallocArenas = mallocArenas ?: master,
        )

    /** Returns optimization-derived JVM flags to append alongside [existingJvmArgs]. */
    public fun optimizationJvmFlags(
        opt: EffectiveOptimizations,
        existingJvmArgs: List<String>,
    ): List<String> =
        buildList {
            if (opt.compactHeap) {
                if (existingJvmArgs.none { it.startsWith("-Xms") }) add(OPTIMIZED_XMS)
                if (existingJvmArgs.none { it.startsWith("-XX:MaxRAMPercentage") }) {
                    add(OPTIMIZED_MAX_RAM_PERCENTAGE)
                }
            }
            if (opt.idleGc && existingJvmArgs.none { it.startsWith("-D$NUCLEUS_IDLE_GC_PROPERTY=") }) {
                add(OPTIMIZED_IDLE_GC_FLAG)
            }
            if (opt.partialRedraw && existingJvmArgs.none { it.startsWith("-D$NUCLEUS_PARTIAL_REDRAW_PROPERTY=") }) {
                add(OPTIMIZED_PARTIAL_REDRAW_FLAG)
            }
            if (opt.mallocArenas && existingJvmArgs.none { it.startsWith("-D$NUCLEUS_MALLOC_ARENA_MAX_PROPERTY=") }) {
                add(OPTIMIZED_MALLOC_ARENA_MAX_FLAG)
            }
        }

    /** Returns the effective [GarbageCollector] honoring explicit GC selection or `opt.serialGc`. */
    public fun resolveGarbageCollector(
        explicitGc: GarbageCollector?,
        opt: EffectiveOptimizations,
    ): GarbageCollector? = explicitGc ?: if (opt.serialGc) GarbageCollector.SERIAL else null
}
