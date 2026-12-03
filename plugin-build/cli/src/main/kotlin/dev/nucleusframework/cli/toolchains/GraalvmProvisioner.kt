package dev.nucleusframework.cli.toolchains

import dev.nucleusframework.cli.config.GraalvmDistribution
import dev.nucleusframework.cli.config.GraalvmToolchainConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.HostArch
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.cli.core.NucleusCliException
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.core.ProcessRunner
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/** Resolved GraalVM installation together with distribution and version metadata. */
data class GraalvmInstallation(
    val home: File,
    val nativeImage: File,
    val isOracle: Boolean,
    val graalvmVersion: String?,
)

/**
 * Resolves a GraalVM installation (`toolchain.home`, `GRAALVM_HOME`, local `~/.nucleus/graalvm` or
 * `~/.gradle/nucleus/graalvm` caches, or auto-download of GraalVM CE / Oracle GraalVM).
 */
internal object GraalvmProvisioner {
    private val json = Json { ignoreUnknownKeys = true }

    /** Resolves or auto-provisions the GraalVM toolchain described by [config]. */
    fun resolve(
        config: GraalvmToolchainConfig,
        logger: CliLogger,
        runner: ProcessRunner,
    ): GraalvmInstallation {
        // 1. Explicit toolchain.home
        config.home?.takeIf { it.isNotBlank() }?.let { explicit ->
            return inspectOrThrow(File(explicit))
        }

        // 2. GRAALVM_HOME environment variable (if distribution matches)
        System.getenv("GRAALVM_HOME")?.takeIf { it.isNotBlank() }?.let { envHome ->
            val dir = File(envHome)
            val inst = inspectOrNull(dir)
            if (inst != null) {
                val wantsOracle = config.distribution == GraalvmDistribution.Oracle
                if (inst.isOracle == wantsOracle) {
                    logger.debug("Using GRAALVM_HOME at ${dir.absolutePath}")
                    return inst
                }
                logger.warn(
                    "Ignoring GRAALVM_HOME at ${dir.absolutePath}: distribution mismatch " +
                        "(expected ${config.distribution.id})",
                )
            }
        }

        // 3. Cached installation in ~/.nucleus/graalvm or ~/.gradle/nucleus/graalvm
        findCached(config)?.let { cached ->
            logger.debug("Reusing cached GraalVM at ${cached.home.absolutePath}")
            return cached
        }

        if (!config.autoDownload) {
            throw NucleusCliException(
                "No GraalVM installation found (set GRAALVM_HOME or enable graalvm.toolchain.autoDownload)",
            )
        }
        return downloadGraalvm(config, logger, runner)
    }

    /** Inspects [home] and returns a [GraalvmInstallation] if `bin/native-image` exists. */
    fun inspectOrNull(home: File): GraalvmInstallation? {
        val niName = if (OsUtils.currentOs == HostOs.Windows) "native-image.cmd" else "native-image"
        val niBin = home.resolve("bin/$niName").takeIf { it.isFile }
            ?: home.resolve("bin/native-image.exe").takeIf { it.isFile }
            ?: return null
        val releaseLines = home.resolve("release").takeIf { it.isFile }?.readLines().orEmpty()
        val isOracle =
            releaseLines.any { line ->
                (line.startsWith("IMPLEMENTOR=") || line.startsWith("VENDOR=")) &&
                    line.contains("Oracle", ignoreCase = true)
            }
        val graalVer =
            releaseLines
                .firstOrNull { it.startsWith("GRAALVM_VERSION=") }
                ?.substringAfter('=')
                ?.trim('"')
                ?.takeIf { it.isNotBlank() }
        return GraalvmInstallation(
            home = home,
            nativeImage = niBin,
            isOracle = isOracle,
            graalvmVersion = graalVer,
        )
    }

    private fun inspectOrThrow(home: File): GraalvmInstallation =
        inspectOrNull(home)
            ?: throw NucleusCliException("Invalid GraalVM home (missing bin/native-image): ${home.absolutePath}")

    private const val SEARCH_MAX_DEPTH = 4

    private fun findCached(config: GraalvmToolchainConfig): GraalvmInstallation? {
        val wantsOracle = config.distribution == GraalvmDistribution.Oracle
        val roots =
            listOf(
                CachePaths.graalvmDir(config.installDir),
                CachePaths.gradleNucleusDir.resolve("graalvm"),
            )
        for (root in roots) {
            if (!root.isDirectory) continue
            val candidates =
                root
                    .walkTopDown()
                    .maxDepth(SEARCH_MAX_DEPTH)
                    .mapNotNull { dir -> if (dir.isDirectory) inspectOrNull(dir) else null }
                    .filter { it.isOracle == wantsOracle }
                    .toList()
            if (candidates.isNotEmpty()) return candidates.first()
        }
        return null
    }

    private fun downloadGraalvm(
        config: GraalvmToolchainConfig,
        logger: CliLogger,
        runner: ProcessRunner,
    ): GraalvmInstallation {
        val osToken =
            when (OsUtils.currentOs) {
                HostOs.Linux -> "linux"
                HostOs.MacOS -> "macos"
                HostOs.Windows -> "windows"
            }
        val archToken = if (OsUtils.currentArch == HostArch.Arm64) "aarch64" else "x64"
        val ext = if (OsUtils.currentOs == HostOs.Windows) "zip" else "tar.gz"

        val (downloadUrl, id) =
            if (config.distribution == GraalvmDistribution.Oracle) {
                logger.warn(
                    "Using Oracle GraalVM (GFTC license): check redistribution terms before charging fees.",
                )
                val ver = config.version ?: "25"
                val url =
                    "https://download.oracle.com/graalvm/$ver/latest/graalvm-jdk-${ver}_${osToken}-${archToken}_bin.$ext"
                url to "graalvm-jdk-$ver-$osToken-$archToken"
            } else {
                resolveCommunityReleaseUrl(config.version, osToken, archToken, ext)
            }

        val installDir = CachePaths.graalvmDir(config.installDir).resolve(id)
        val archive = installDir.resolve("graalvm.$ext")
        logger.lifecycle("Auto-provisioning GraalVM ($id) from $downloadUrl")
        HttpDownloader.downloadFile(downloadUrl, archive, logger)
        val unpackDir = installDir.resolve("unpacked")
        HttpDownloader.extractArchive(archive, unpackDir, runner)
        archive.delete()

        return unpackDir
            .walkTopDown()
            .maxDepth(SEARCH_MAX_DEPTH)
            .mapNotNull { if (it.isDirectory) inspectOrNull(it) else null }
            .firstOrNull()
            ?: throw NucleusCliException("Could not find bin/native-image inside ${unpackDir.absolutePath}")
    }

    private fun resolveCommunityReleaseUrl(
        version: String?,
        osToken: String,
        archToken: String,
        ext: String,
    ): Pair<String, String> {
        val apiUrl = "https://api.github.com/repos/graalvm/graalvm-ce-builds/releases?per_page=10"
        val releases = json.parseToJsonElement(HttpDownloader.fetchText(apiUrl)).jsonArray
        val suffix = "_${osToken}-${archToken}_bin.$ext"
        for (rel in releases) {
            val obj = rel.jsonObject
            val tag = obj["tag_name"]?.jsonPrimitive?.content
            val matchesVersion = tag != null && (version == null || tag.contains(version))
            val assetUrl =
                if (matchesVersion) {
                    obj["assets"]
                        ?.jsonArray
                        ?.firstOrNull { a ->
                            val name = a.jsonObject["name"]?.jsonPrimitive?.content.orEmpty()
                            name.startsWith("graalvm-community-jdk-") && name.endsWith(suffix)
                        }?.jsonObject
                        ?.get("browser_download_url")
                        ?.jsonPrimitive
                        ?.content
                } else {
                    null
                }
            if (tag != null && assetUrl != null) {
                return assetUrl to "graalvm-community-$tag-$osToken-$archToken"
            }
        }
        throw NucleusCliException(
            "No GraalVM Community Edition release found for $osToken/$archToken (version=${version ?: "latest"})",
        )
    }
}
