package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.DebugConfig
import dev.nucleusframework.packaging.ExperimentalNucleusPackagingApi
import dev.nucleusframework.packaging.InternalNucleusPackagingApi
import dev.nucleusframework.packaging.NucleusLogger

/**
 * Shared computation of development debug `-D` flags (partial-redraw tint/stats/verify and
 * recomposition overlay) used by both `NucleusPackaging.runJvmArgs` and the Gradle plugin.
 */
@OptIn(ExperimentalNucleusPackagingApi::class)
@InternalNucleusPackagingApi
public object NucleusDebugFlags {
    /** Runtime switch enabling partial-redraw tint visualization. */
    public const val PARTIAL_REDRAW_TINT_PROPERTY: String = "nucleus.tao.partialRedraw.tint"

    /** Runtime switch enabling partial-redraw debug statistics. */
    public const val PARTIAL_REDRAW_STATS_PROPERTY: String = "nucleus.tao.partialRedraw.debug"

    /** Runtime switch enabling partial-redraw verification. */
    public const val PARTIAL_REDRAW_VERIFY_PROPERTY: String = "nucleus.tao.partialRedraw.verify"

    /** Runtime switch enabling the recomposition overlay. */
    public const val RECOMPOSITION_PROPERTY: String = "nucleus.compose.recomposition"

    /** Runtime switch configuring the top-N recomposition counter limit. */
    public const val RECOMPOSITION_TOP_PROPERTY: String = "nucleus.compose.recomposition.top"

    private val PARTIAL_REDRAW_SWITCHES: Set<String> = setOf("tint", "stats", "verify")
    private val KNOWN_SWITCHES: Set<String> = PARTIAL_REDRAW_SWITCHES + "recomposition"

    /** Parses a comma-separated switch string (e.g. `"tint,stats"`) into a normalized set. */
    public fun parseSwitches(raw: String?): Set<String> =
        raw
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
            .toSet()

    /** Computes `-D` flags from [debug] and ad-hoc [requestedSwitches], logging warnings via [logger]. */
    public fun resolve(
        debug: DebugConfig,
        partialRedrawEnabled: Boolean,
        requestedSwitches: Set<String>,
        logger: NucleusLogger,
        switchSourceLabel: String = "debug",
    ): List<String> {
        val normalized = requestedSwitches.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        (normalized - KNOWN_SWITCHES).forEach {
            logger.warn(
                "Nucleus: unknown $switchSourceLabel switch '$it' (known: ${KNOWN_SWITCHES.joinToString()})",
            )
        }
        val tint = debug.partialRedrawTint || "tint" in normalized
        val stats = debug.partialRedrawStats || "stats" in normalized
        val verify = debug.partialRedrawVerify || "verify" in normalized
        if ((tint || stats || verify) && !partialRedrawEnabled) {
            logger.warn(
                "Nucleus: debug { partialRedraw { } } needs partial redraw, which is off " +
                    "(nucleusOptimization { partialRedraw = true }); every frame repaints in full.",
            )
        }
        return buildList {
            if (tint) add("-D$PARTIAL_REDRAW_TINT_PROPERTY=true")
            if (stats) add("-D$PARTIAL_REDRAW_STATS_PROPERTY=true")
            if (verify) add("-D$PARTIAL_REDRAW_VERIFY_PROPERTY=true")
            if (debug.recompositionOverlay || "recomposition" in normalized) {
                add("-D$RECOMPOSITION_PROPERTY=true")
                add("-D$RECOMPOSITION_TOP_PROPERTY=${debug.recompositionTop}")
            }
        }
    }
}
