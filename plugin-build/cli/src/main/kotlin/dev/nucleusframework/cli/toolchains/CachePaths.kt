package dev.nucleusframework.cli.toolchains

import java.io.File

/**
 * Resolves Nucleus CLI cache directories under `$NUCLEUS_HOME` (default `~/.nucleus`), while also
 * inspecting `~/.gradle/nucleus` so toolchains previously provisioned by the Gradle plugin are
 * reused without re-downloading.
 */
internal object CachePaths {
    /** Primary writable cache root (`$NUCLEUS_HOME` or `~/.nucleus`). */
    val rootDir: File
        get() {
            val env = System.getenv("NUCLEUS_HOME")?.takeIf { it.isNotBlank() }
            return if (env != null) File(env) else File(System.getProperty("user.home"), ".nucleus")
        }

    /** Optional legacy Gradle-plugin cache directory (`~/.gradle/nucleus`) for read-through reuse. */
    val gradleNucleusDir: File
        get() {
            val gradleHome = System.getenv("GRADLE_USER_HOME")?.takeIf { it.isNotBlank() }
            val base = if (gradleHome != null) File(gradleHome) else File(System.getProperty("user.home"), ".gradle")
            return base.resolve("nucleus")
        }

    /** Directory where provisioned Node.js runtimes are cached. */
    fun nodeDir(customInstallDir: String? = null): File =
        customInstallDir?.takeIf { it.isNotBlank() }?.let(::File) ?: rootDir.resolve("nodejs")

    /** Directory where pinned electron-builder toolchains are installed. */
    fun electronBuilderDir(lockHash: String): File = rootDir.resolve("electron-builder/$lockHash")

    /** Directory where auto-downloaded OpenJDK toolchains are cached. */
    fun jdkDir(): File = rootDir.resolve("jdk")

    /** Directory where auto-downloaded GraalVM toolchains are cached. */
    fun graalvmDir(customInstallDir: String? = null): File =
        customInstallDir?.takeIf { it.isNotBlank() }?.let(::File) ?: rootDir.resolve("graalvm")

    /** Directory where downloaded ProGuard JARs are cached. */
    fun proguardDir(version: String): File = rootDir.resolve("proguard/$version")

    /** Directory where the Oracle GraalVM Reachability Metadata Repository zip is cached. */
    fun metadataRepoDir(version: String): File = rootDir.resolve("graalvm-metadata-repo/$version")
}
