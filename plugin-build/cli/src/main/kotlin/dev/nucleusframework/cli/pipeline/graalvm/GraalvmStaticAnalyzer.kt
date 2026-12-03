package dev.nucleusframework.cli.pipeline.graalvm

import dev.nucleusframework.desktop.application.internal.analyzer.BytecodeAnalyzer
import dev.nucleusframework.desktop.application.internal.analyzer.buildReachabilityMetadataJson
import java.io.File

private const val DEFAULT_TARGET_JAVA_VERSION = 25

/**
 * Static bytecode analyzer for GraalVM reachability metadata, delegating 100% to `:core`'s
 * full 11-detector [BytecodeAnalyzer] and [buildReachabilityMetadataJson].
 */
internal object GraalvmStaticAnalyzer {
    fun analyze(
        jars: List<File>,
        outputDir: File,
        projectClassDirs: Collection<File> = emptyList(),
        detectOrphanProjectClasses: Boolean = false,
        reflectionForProjectClasses: Boolean = false,
        targetJavaVersion: Int = DEFAULT_TARGET_JAVA_VERSION,
    ): GraalvmMetadataEngine.StaticAnalysisStats {
        outputDir.mkdirs()
        val existing = jars.filter { it.exists() }
        if (existing.isEmpty()) {
            outputDir.resolve("reachability-metadata.json").writeText("{}\n")
            return GraalvmMetadataEngine.StaticAnalysisStats(0, 0, 0)
        }
        val result =
            BytecodeAnalyzer.analyzeClasspath(
                files = existing,
                projectClassDirs = projectClassDirs,
                detectOrphanProjectClasses = detectOrphanProjectClasses,
                reflectionForProjectClasses = reflectionForProjectClasses,
                targetJavaVersion = targetJavaVersion,
            )
        val reflection = result.allReflectionEntries
        val jni = result.jniEntries
        val resources = result.resourcePatterns
        val json = buildReachabilityMetadataJson(reflection, jni, resources)
        outputDir.resolve("reachability-metadata.json").writeText(json)
        return GraalvmMetadataEngine.StaticAnalysisStats(
            reflectionTypes = reflection.size,
            jniTypes = jni.size,
            bundles = resources.size,
        )
    }
}
