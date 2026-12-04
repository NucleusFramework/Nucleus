package dev.nucleusframework.desktop.application.internal

import org.gradle.api.logging.Logger

/** `-Pnucleus.debug=tint,stats,verify,recomposition`: debug switches for one run, on top of `debug { }`. */
internal const val NUCLEUS_DEBUG_GRADLE_PROPERTY = "nucleus.debug"

/** Runtime switches the `debug { }` DSL maps to; keep in sync with window-runtime. */
internal const val PARTIAL_REDRAW_TINT_PROPERTY = NucleusDebugFlags.PARTIAL_REDRAW_TINT_PROPERTY
internal const val PARTIAL_REDRAW_STATS_PROPERTY = NucleusDebugFlags.PARTIAL_REDRAW_STATS_PROPERTY
internal const val PARTIAL_REDRAW_VERIFY_PROPERTY = NucleusDebugFlags.PARTIAL_REDRAW_VERIFY_PROPERTY
internal const val RECOMPOSITION_PROPERTY = NucleusDebugFlags.RECOMPOSITION_PROPERTY
internal const val RECOMPOSITION_TOP_PROPERTY = NucleusDebugFlags.RECOMPOSITION_TOP_PROPERTY

/**
 * The `run` task's `-D` flags for [JvmApplicationData.debug], plus the switches
 * named in [cli] (the `nucleus.debug` Gradle property, comma-separated).
 */
internal fun nucleusDebugJvmArgs(
    app: JvmApplicationData,
    cli: String?,
    logger: Logger,
): List<String> =
    NucleusDebugFlags.resolve(
        debug = app.toPackagingConfig().debug,
        partialRedrawEnabled = app.optPartialRedraw,
        requestedSwitches = NucleusDebugFlags.parseSwitches(cli),
        logger = logger.asNucleusLogger(),
        switchSourceLabel = "-P$NUCLEUS_DEBUG_GRADLE_PROPERTY",
    )
