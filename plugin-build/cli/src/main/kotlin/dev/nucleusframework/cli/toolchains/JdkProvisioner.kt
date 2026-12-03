package dev.nucleusframework.cli.toolchains

import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.HostArch
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.NucleusCliException
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/** Probed capabilities and metadata of a packaging JDK. */
data class JdkInfo(
    val javaHome: File,
    val featureVersion: Int,
    val rawVersion: String,
    val availableModules: List<String>,
    val hasJlink: Boolean,
    val hasJpackage: Boolean,
    val hasJdeps: Boolean,
    val hasKeytool: Boolean,
)

/**
 * Resolves the packaging JDK (explicit `javaHome`, `JAVA_HOME`, optional auto-downloaded latest
 * OpenJDK when `nucleusOptimization.lastJdk` is enabled, or current JVM) and probes its version
 * and available JPMS modules.
 */
internal object JdkProvisioner {
    private const val LATEST_JDK_FEATURE = 25
    private const val MIN_PACKAGING_JDK = 17
    private val json = Json { ignoreUnknownKeys = true }

    /** Resolves the packaging JDK home directory. */
    fun resolveJavaHome(
        configuredJavaHome: String?,
        autoDownloadLatest: Boolean,
        logger: CliLogger,
        runner: ProcessRunner,
    ): File {
        if (!configuredJavaHome.isNullOrBlank()) {
            val dir = File(configuredJavaHome)
            if (!OsUtils.jvmTool(dir, "java").isFile) {
                throw NucleusCliException("Configured javaHome does not contain bin/java: ${dir.absolutePath}")
            }
            return dir
        }

        if (autoDownloadLatest) {
            findCachedJdk(LATEST_JDK_FEATURE)?.let {
                logger.debug("Reusing cached latest JDK $LATEST_JDK_FEATURE at ${it.absolutePath}")
                return it
            }
            return downloadAdoptiumJdk(LATEST_JDK_FEATURE, logger, runner)
        }

        val envHome = System.getenv("JAVA_HOME")?.takeIf { it.isNotBlank() }?.let(::File)
        if (envHome != null && OsUtils.jvmTool(envHome, "java").isFile) {
            return envHome
        }
        return File(System.getProperty("java.home"))
    }

    /** Probes [javaHome] for its JDK feature version, available modules, and packaging tools. */
    fun probe(
        javaHome: File,
        runner: ProcessRunner,
    ): JdkInfo {
        val javaBin = OsUtils.jvmTool(javaHome, "java")
        if (!javaBin.isFile) {
            throw NucleusCliException("Invalid javaHome (missing bin/java): ${javaHome.absolutePath}")
        }
        val verResult =
            runner.run(
                ProcessSpec(
                    executable = javaBin,
                    args = listOf("-version"),
                    logMode = LogMode.Never,
                ),
            )
        val combined = (verResult.stderr + "\n" + verResult.stdout).trim()
        val versionMatch = Regex("""version "([^"]+)"""").find(combined)
        val rawVersion = versionMatch?.groupValues?.get(1) ?: readReleaseVersion(javaHome) ?: "unknown"
        val featureVersion = parseFeatureVersion(rawVersion)

        val modResult =
            runner.run(
                ProcessSpec(
                    executable = javaBin,
                    args = listOf("--list-modules"),
                    checkExitCode = false,
                    logMode = LogMode.Never,
                ),
            )
        val modules =
            modResult.stdout
                .lineSequence()
                .map { it.substringBefore('@').trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
                .toList()

        return JdkInfo(
            javaHome = javaHome,
            featureVersion = featureVersion,
            rawVersion = rawVersion,
            availableModules = modules,
            hasJlink = OsUtils.jvmTool(javaHome, "jlink").isFile,
            hasJpackage = OsUtils.jvmTool(javaHome, "jpackage").isFile,
            hasJdeps = OsUtils.jvmTool(javaHome, "jdeps").isFile,
            hasKeytool = OsUtils.jvmTool(javaHome, "keytool").isFile,
        )
    }

    /** Validates that [info] satisfies minimum requirements for jlink/jpackage packaging. */
    fun validateForPackaging(info: JdkInfo) {
        if (info.featureVersion < MIN_PACKAGING_JDK) {
            dev.nucleusframework.cli.core.cliFail(
                "Nucleus packaging requires JDK $MIN_PACKAGING_JDK+, but found ${info.rawVersion} " +
                    "at ${info.javaHome.absolutePath}",
            )
        }
        if (!info.hasJlink) {
            dev.nucleusframework.cli.core.cliFail("JDK at ${info.javaHome.absolutePath} is missing 'jlink'")
        }
        if (!info.hasJpackage) {
            dev.nucleusframework.cli.core.cliFail("JDK at ${info.javaHome.absolutePath} is missing 'jpackage'")
        }
    }

    internal fun parseFeatureVersion(raw: String): Int {
        val cleaned = raw.trim().removePrefix("1.")
        val major = cleaned.takeWhile { it.isDigit() }
        return major.toIntOrNull() ?: 0
    }

    private fun readReleaseVersion(javaHome: File): String? =
        javaHome
            .resolve("release")
            .takeIf { it.isFile }
            ?.readLines()
            ?.firstOrNull { it.startsWith("JAVA_VERSION=") }
            ?.substringAfter('=')
            ?.trim('"')

    private fun findCachedJdk(featureVersion: Int): File? {
        val searchDirs = listOf(CachePaths.jdkDir(), CachePaths.gradleNucleusDir.resolve("jdk"))
        for (base in searchDirs) {
            if (!base.isDirectory) continue
            val direct = base.listFiles()?.filter { it.isDirectory && it.name.contains("$featureVersion") }.orEmpty()
            for (dir in direct) {
                val marker = dir.resolve(".nucleus-home")
                if (marker.isFile) {
                    val home = File(marker.readText().trim())
                    if (OsUtils.jvmTool(home, "jpackage").isFile) return home
                }
                val candidate = findJavaHomeInside(dir)
                if (candidate != null) return candidate
            }
        }
        return null
    }

    private fun downloadAdoptiumJdk(
        featureVersion: Int,
        logger: CliLogger,
        runner: ProcessRunner,
    ): File {
        val osToken =
            when (OsUtils.currentOs) {
                HostOs.Linux -> "linux"
                HostOs.MacOS -> "mac"
                HostOs.Windows -> "windows"
            }
        val archToken = if (OsUtils.currentArch == HostArch.Arm64) "aarch64" else "x64"
        val apiUrl =
            "https://api.adoptium.net/v3/assets/latest/$featureVersion/hotspot" +
                "?architecture=$archToken&image_type=jdk&os=$osToken&vendor=eclipse"
        logger.lifecycle("Auto-provisioning OpenJDK $featureVersion ($osToken/$archToken)")
        val body = HttpDownloader.fetchText(apiUrl)
        val first =
            json.parseToJsonElement(body).jsonArray.firstOrNull()?.jsonObject
                ?: dev.nucleusframework.cli.core.cliFail(
                    "No Adoptium OpenJDK $featureVersion build found for $osToken/$archToken",
                )
        val pkg =
            first["binary"]?.jsonObject?.get("package")?.jsonObject
                ?: dev.nucleusframework.cli.core.cliFail("Malformed Adoptium response: missing binary.package")
        val downloadUrl =
            pkg["link"]?.jsonPrimitive?.content
                ?: dev.nucleusframework.cli.core.cliFail("Malformed Adoptium response: missing package.link")
        val sha256 = pkg["checksum"]?.jsonPrimitive?.content
        val fileName =
            pkg["name"]?.jsonPrimitive?.content
                ?: dev.nucleusframework.cli.core.cliFail("Malformed Adoptium response: missing package.name")

        val installRoot = CachePaths.jdkDir().resolve("temurin-$featureVersion-$osToken-$archToken")
        val archive = installRoot.resolve(fileName)
        HttpDownloader.downloadFile(downloadUrl, archive, logger, expectedSha256 = sha256)
        val unpackDir = installRoot.resolve("unpacked")
        HttpDownloader.extractArchive(archive, unpackDir, runner)
        archive.delete()

        val home =
            findJavaHomeInside(unpackDir)
                ?: dev.nucleusframework.cli.core.cliFail(
                    "Could not locate JDK home inside ${unpackDir.absolutePath}",
                )
        installRoot.resolve(".nucleus-home").writeText(home.absolutePath)
        return home
    }

    private const val SEARCH_MAX_DEPTH = 4

    private fun findJavaHomeInside(root: File): File? =
        root
            .walkTopDown()
            .maxDepth(SEARCH_MAX_DEPTH)
            .firstOrNull { it.isDirectory && OsUtils.jvmTool(it, "jpackage").isFile }
}
