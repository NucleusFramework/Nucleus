package dev.nucleusframework.cli.toolchains

import dev.nucleusframework.cli.config.ProguardConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.NucleusCliException
import java.io.File

/**
 * Resolves or downloads the ProGuard CLI classpath (`proguard-base` + `proguard-core` +
 * `kotlin-metadata-jvm` if needed) from Maven Central so ProGuard works without Gradle.
 */
internal object ProguardProvisioner {
    private const val MAVEN_CENTRAL = "https://repo1.maven.org/maven2"
    private const val PROGUARD_CORE_VERSION = "9.1.7"
    private const val JSON_VERSION = "20231013"

    /** Resolves the list of JAR files needed on ProGuard's classpath. */
    fun resolveClasspath(
        config: ProguardConfig,
        projectDir: File,
        logger: CliLogger,
    ): List<File> {
        config.proguardJar?.takeIf { it.isNotBlank() }?.let { explicit ->
            val file = File(explicit).let { if (it.isAbsolute) it else projectDir.resolve(explicit) }
            if (!file.isFile) throw NucleusCliException("Configured proguardJar not found: ${file.absolutePath}")
            return listOf(file)
        }

        val version = config.version
        val cacheDir = CachePaths.proguardDir(version)
        val artifacts =
            listOf(
                Triple("com/guardsquare", "proguard-base", version),
                Triple("com/guardsquare", "proguard-core", PROGUARD_CORE_VERSION),
                Triple("org/json", "json", JSON_VERSION),
            )

        return artifacts.map { (groupPath, artifact, ver) ->
            val jarName = "$artifact-$ver.jar"
            val cached = cacheDir.resolve(jarName)
            if (cached.isFile) {
                cached
            } else {
                // Reuse local Maven repository if present before hitting network.
                val m2 =
                    File(System.getProperty("user.home"), ".m2/repository/$groupPath/$artifact/$ver/$jarName")
                if (m2.isFile) {
                    m2
                } else {
                    val url = "$MAVEN_CENTRAL/$groupPath/$artifact/$ver/$jarName"
                    HttpDownloader.downloadFile(url, cached, logger)
                }
            }
        }
    }
}
