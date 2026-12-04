package dev.nucleusframework.packaging

import java.io.File

/**
 * Resolved filesystem inputs passed to packaging steps by a build-system adapter.
 *
 * Unlike CLI input discovery (build commands, globs, or nested boot-JAR unpacking), every path in
 * [PackagingInputs] is already resolved by the calling build tool (Gradle, CLI, Kotlin Toolchain,
 * Maven, Bazel, etc.).
 */
@ExperimentalNucleusPackagingApi
public data class PackagingInputs(
    /** Fully qualified application main class (e.g. `com.example.MainKt`). */
    val mainClass: String,
    /** Primary compiled application JAR. */
    val mainJar: File,
    /** Complete runtime classpath JARs (including [mainJar]). */
    val runtimeJars: List<File>,
    /** Root output directory where packaging steps write their artifacts. */
    val outputDir: File,
    /** Project base directory used to resolve relative asset paths in [PackagingConfig]. */
    val projectDir: File,
    /** Optional platform-layered resources directory (`common/`, `linux/`, `macos/`, `windows/`). */
    val appResourcesDir: File? = null,
    /** Optional project resource directories auto-registered for GraalVM native-image inclusion. */
    val projectResourceDirs: List<File> = emptyList(),
    /** Optional compiled class directories scanned for GraalVM static metadata analysis. */
    val projectClassDirs: List<File> = emptyList(),
    /** Resolved JDK home directory (used for `jlink`, `jpackage`, `jdeps`, and AOT training). */
    val javaHome: File? = null,
    /** Resolved GraalVM home directory (used for `native-image`). */
    val graalvmHome: File? = null,
    /** Resolved Node.js home directory (used for `electron-builder`). */
    val nodeHome: File? = null,
    /** Resolved ProGuard JAR file. */
    val proguardJar: File? = null,
)
