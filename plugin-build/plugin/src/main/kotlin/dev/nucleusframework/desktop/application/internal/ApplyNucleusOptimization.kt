package dev.nucleusframework.desktop.application.internal

import org.gradle.api.Project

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

internal fun JvmApplicationData.toEffectiveOptimizations(): EffectiveOptimizations =
    NucleusOptimization.resolve(
        master = nucleusOptimization,
        serialGc = nucleusOptimizationSettings.serialGc,
        compactHeap = nucleusOptimizationSettings.compactHeap,
        singleJar = nucleusOptimizationSettings.singleJar,
        idleGc = nucleusOptimizationSettings.idleGc,
        lastJdk = nucleusOptimizationSettings.lastJdk,
        partialRedraw = nucleusOptimizationSettings.partialRedraw,
        mallocArenas = nucleusOptimizationSettings.mallocArenas,
    )

/**
 * Applies [JvmApplicationData.nucleusOptimization] JVM flags without clobbering an
 * explicit collector or heap flags already on [app].
 */
internal fun applyNucleusOptimization(app: JvmApplicationData) {
    val opt = app.toEffectiveOptimizations()
    app.garbageCollector = NucleusOptimization.resolveGarbageCollector(app.garbageCollector, opt)
    app.jvmArgs.addAll(NucleusOptimization.optimizationJvmFlags(opt, app.jvmArgs))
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
