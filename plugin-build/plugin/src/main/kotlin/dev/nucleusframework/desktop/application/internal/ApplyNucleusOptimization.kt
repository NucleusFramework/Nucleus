package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.GarbageCollector
import org.gradle.api.Project

internal const val OPTIMIZED_XMS = "-Xms32m"
internal const val OPTIMIZED_MAX_RAM_PERCENTAGE = "-XX:MaxRAMPercentage=25"

/**
 * Runtime flag read by `nucleus-application` to arm idle GC. Keep in sync with `NucleusOptimization`.
 * Also baked into `nucleus-app.properties` as [NUCLEUS_IDLE_GC_RESOURCE_KEY], since a native image
 * has no launcher `.cfg` to carry the `-D`.
 */
internal const val NUCLEUS_IDLE_GC_PROPERTY = "nucleus.optimization.idleGc"
internal const val OPTIMIZED_IDLE_GC_FLAG = "-D$NUCLEUS_IDLE_GC_PROPERTY=true"
internal const val NUCLEUS_IDLE_GC_RESOURCE_KEY = "optimization.idleGc"

/**
 * Runtime flag read by `window-runtime` (`PartialRedraw`) to turn partial redraw on.
 * Also baked into `nucleus-app.properties` as [NUCLEUS_PARTIAL_REDRAW_RESOURCE_KEY], for
 * native images.
 */
internal const val NUCLEUS_PARTIAL_REDRAW_PROPERTY = "nucleus.tao.partialRedraw"
internal const val OPTIMIZED_PARTIAL_REDRAW_FLAG = "-D$NUCLEUS_PARTIAL_REDRAW_PROPERTY=true"
internal const val NUCLEUS_PARTIAL_REDRAW_RESOURCE_KEY = "optimization.partialRedraw"

/**
 * Runtime flag read by `linux-hidpi` (`capLinuxMallocArenas`) to cap glibc's malloc arenas.
 * Also baked into `nucleus-app.properties` as [NUCLEUS_MALLOC_ARENA_MAX_RESOURCE_KEY], for
 * native images.
 */
internal const val NUCLEUS_MALLOC_ARENA_MAX_PROPERTY = "nucleus.optimization.mallocArenaMax"
internal const val OPTIMIZED_MALLOC_ARENA_MAX = 2
internal const val OPTIMIZED_MALLOC_ARENA_MAX_FLAG = "-D$NUCLEUS_MALLOC_ARENA_MAX_PROPERTY=$OPTIMIZED_MALLOC_ARENA_MAX"
internal const val NUCLEUS_MALLOC_ARENA_MAX_RESOURCE_KEY = "optimization.mallocArenaMax"

internal val JvmApplicationData.optSerialGc: Boolean
    get() = nucleusOptimizationSettings.serialGc ?: nucleusOptimization

internal val JvmApplicationData.optCompactHeap: Boolean
    get() = nucleusOptimizationSettings.compactHeap ?: nucleusOptimization

internal val JvmApplicationData.optSingleJar: Boolean
    get() = nucleusOptimizationSettings.singleJar ?: nucleusOptimization

internal val JvmApplicationData.optIdleGc: Boolean
    get() = nucleusOptimizationSettings.idleGc ?: nucleusOptimization

internal val JvmApplicationData.optLastJdk: Boolean
    get() = nucleusOptimizationSettings.lastJdk ?: nucleusOptimization

internal val JvmApplicationData.optPartialRedraw: Boolean
    get() = nucleusOptimizationSettings.partialRedraw ?: nucleusOptimization

internal val JvmApplicationData.optMallocArenas: Boolean
    get() = nucleusOptimizationSettings.mallocArenas ?: nucleusOptimization

/** Opt-in only: the master boolean does not turn it on (prototype). */
internal val JvmApplicationData.optNoJavaDesktop: Boolean
    get() = nucleusOptimizationSettings.noJavaDesktop ?: false

/** Modules dropped from the runtime image by [optNoJavaDesktop]. */
internal val NO_JAVA_DESKTOP_REMOVED_MODULES = setOf("java.desktop", "jdk.accessibility", "jdk.unsupported.desktop")

/**
 * The modules `java.desktop` requires (`java.datatransfer` and `java.xml` transitively, `java.prefs`
 * not), which the rest of the app may still use: jlink resolved them through `java.desktop`, so an
 * app never had to list them. Zayit crashed at startup without `java.prefs` (multiplatform-settings'
 * no-arg `Settings()` is `java.util.prefs`).
 */
internal val NO_JAVA_DESKTOP_KEPT_MODULES = listOf("java.datatransfer", "java.prefs", "java.xml")

/** The jlink module list of [app], without `java.desktop` when [optNoJavaDesktop] is on. */
internal fun runtimeModules(app: JvmApplicationData): List<String> {
    val modules = app.nativeDistributions.modules
    if (!app.optNoJavaDesktop) return modules
    return (modules.filterNot { it in NO_JAVA_DESKTOP_REMOVED_MODULES } + NO_JAVA_DESKTOP_KEPT_MODULES).distinct()
}

internal val JvmApplicationData.optStoredJars: Boolean
    get() = nucleusOptimizationSettings.storedJars ?: nucleusOptimization

/**
 * Applies [JvmApplicationData.nucleusOptimization] JVM flags without clobbering an
 * explicit collector or heap flags already on [app].
 */
internal fun applyNucleusOptimization(app: JvmApplicationData) {
    if (app.optSerialGc && app.garbageCollector == null) {
        app.garbageCollector = GarbageCollector.SERIAL
    }
    if (app.optCompactHeap) {
        if (app.jvmArgs.none { it.startsWith("-Xms") }) {
            app.jvmArgs.add(OPTIMIZED_XMS)
        }
        if (app.jvmArgs.none { it.startsWith("-XX:MaxRAMPercentage") }) {
            app.jvmArgs.add(OPTIMIZED_MAX_RAM_PERCENTAGE)
        }
    }
    if (app.optIdleGc && app.jvmArgs.none { it.startsWith("-D$NUCLEUS_IDLE_GC_PROPERTY=") }) {
        app.jvmArgs.add(OPTIMIZED_IDLE_GC_FLAG)
    }
    if (app.optPartialRedraw && app.jvmArgs.none { it.startsWith("-D$NUCLEUS_PARTIAL_REDRAW_PROPERTY=") }) {
        app.jvmArgs.add(OPTIMIZED_PARTIAL_REDRAW_FLAG)
    }
    if (app.optMallocArenas && app.jvmArgs.none { it.startsWith("-D$NUCLEUS_MALLOC_ARENA_MAX_PROPERTY=") }) {
        app.jvmArgs.add(OPTIMIZED_MALLOC_ARENA_MAX_FLAG)
    }
}

/**
 * Points packaging / `run` at an auto-downloaded current OpenJDK when
 * [JvmApplicationData.optLastJdk] is on. An explicit `javaHome` wins. The
 * [org.gradle.api.provider.ValueSource] stays lazy — listing tasks does not
 * download the JDK.
 */
internal fun applyNucleusOptimizationJdk(
    project: Project,
    app: JvmApplicationData,
) {
    if (!app.optLastJdk || app.hasCustomJavaHome || app.javaHomeOverride != null) return
    app.javaHomeOverride =
        project.providers.of(NucleusJdkToolchainValueSource::class.java) { spec ->
            spec.parameters.installBaseDir.set(
                project.gradle.gradleUserHomeDir.resolve("nucleus/jdk").absolutePath,
            )
        }
}
