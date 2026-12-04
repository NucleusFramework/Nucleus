package dev.nucleusframework.cli.config

import dev.nucleusframework.packaging.PackagingConfig
import kotlinx.serialization.Serializable

/**
 * Root declarative configuration for the Nucleus CLI (`nucleus.toml`, `nucleus.yaml`, or
 * `nucleus.json`), combining CLI-specific input discovery ([build]) with the shared
 * build-system-agnostic [PackagingConfig] ([application]).
 */
@Serializable
data class NucleusConfig(
    val build: BuildInputConfig = BuildInputConfig(),
    val application: PackagingConfig = PackagingConfig(),
)

/**
 * Build-system-agnostic inputs telling the CLI where the compiled JVM artifacts live (from Amper,
 * Maven, Bazel, Mill, sbt, `kotlinc`, or any custom script).
 */
@Serializable
data class BuildInputConfig(
    /** Optional shell command executed before packaging (skipped with `--skip-build`). */
    val command: String? = null,
    /** Working directory for [command] (defaults to config directory). */
    val workingDir: String? = null,
    /** Application entry point FQN; auto-detected from `Main-Class` manifest attribute when unset. */
    val mainClass: String? = null,
    /** Explicit primary application JAR path. */
    val mainJar: String? = null,
    /** Directory containing runtime dependency JARs (and optionally the main JAR). */
    val classpathDir: String? = null,
    /** Path to a classpath file (entries separated by newlines, `:`, or `;`). */
    val classpathFile: String? = null,
    /** Explicit list of JAR paths or directories forming the runtime classpath. */
    val classpath: List<String> = emptyList(),
    /** Pre-built fat/uber/deploy JAR (Bazel `*_deploy.jar`, Mill assembly, Maven shade). */
    val uberJar: String? = null,
    /** Root directory of platform-layered application resources (`common/`, `linux/`, `macos/`, `windows/`). */
    val appResourcesDir: String? = null,
    /** Project resource directories auto-registered for GraalVM native-image inclusion. */
    val projectResourceDirs: List<String> = emptyList(),
    /** Project compiled class directories scanned for GraalVM orphan/reflective class detection. */
    val projectClassDirs: List<String> = emptyList(),
    /** Output directory for all generated packaging artifacts. */
    val outputDir: String = "build/nucleus",
)
