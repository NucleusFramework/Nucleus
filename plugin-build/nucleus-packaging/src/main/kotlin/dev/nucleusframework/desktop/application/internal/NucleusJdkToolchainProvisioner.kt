package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.NucleusLogger
import dev.nucleusframework.packaging.ProcessExecutor
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Feature version of the pinned OpenJDK used when `nucleusOptimization.lastJdk` is enabled. */
public const val OPENJDK_27_FEATURE: Int = 27

/** Build number of the pinned OpenJDK 27 GA release. */
public const val OPENJDK_27_BUILD: Int = 35

/** Official download hash for the pinned OpenJDK 27 GA release. */
public const val OPENJDK_27_HASH: String = "55ce5470a6294008af0057ff4626d0e5"

/** Install directory prefix for the pinned OpenJDK 27 GA release. */
public const val OPENJDK_27_INSTALL_ID: String = "openjdk-27"

private const val OPENJDK_27_DOWNLOAD_BASE =
    "https://download.java.net/java/GA/jdk27/$OPENJDK_27_HASH/$OPENJDK_27_BUILD/GPL"

/** BellSoft Liberica JDK 27 download URL for macOS Intel (Oracle dropped macOS x64). */
public const val LIBERICA_27_MACOS_X64_URL: String =
    "https://github.com/bell-sw/Liberica/releases/download/27+36/bellsoft-jdk27+36-macos-amd64.tar.gz"

/** BellSoft Liberica JDK 27 download URL for Windows ARM64 (Oracle dropped Windows aarch64). */
public const val LIBERICA_27_WINDOWS_AARCH64_URL: String =
    "https://github.com/bell-sw/Liberica/releases/download/27+36/bellsoft-jdk27+36-windows-aarch64.zip"

private const val LIBERICA_27_MACOS_X64_SHA1 = "00c2e885219f9454a08aae944175758c8c2d3831"
private const val LIBERICA_27_WINDOWS_AARCH64_SHA1 = "a0f9353138c99b090c101d452fea9373d7ac9523"
private const val LIBERICA_27_INSTALL_ID = "liberica-jdk-27"

/** Target platform and installation base directory for [NucleusJdkToolchainProvisioner]. */
public data class NucleusJdkToolchainRequest(
    val os: OS,
    val arch: Arch,
    val installBaseDir: File,
)

/**
 * Downloads and caches OpenJDK 27 for the JVM packaging toolchain, mirroring
 * [GraalvmToolchainProvisioner] for native-image.
 *
 * `NUCLEUS_JDK_HOME` pointing at a valid JDK 27 installation bypasses the
 * download. macOS Intel and Windows aarch64 fall back to BellSoft Liberica
 * JDK 27 (Oracle dropped those ports).
 */
@Suppress("TooManyFunctions")
public object NucleusJdkToolchainProvisioner {
    private const val MARKER_FILE = ".nucleus-provisioned"
    private const val ENV_JDK_HOME = "NUCLEUS_JDK_HOME"

    /** Resolves or downloads OpenJDK 27 for [request], returning its `JAVA_HOME`. */
    public fun provision(
        request: NucleusJdkToolchainRequest,
        exec: ProcessExecutor,
        logger: NucleusLogger,
    ): File {
        environmentOverride(logger)?.let { return it }

        val id = installationId(request)
        val installDir = File(request.installBaseDir, id)
        readMarker(installDir)?.let { return it }

        return ToolchainDownloads.withInstallLock(request.installBaseDir, id) {
            readMarker(installDir) ?: downloadAndInstall(request, id, installDir, exec, logger)
        }
    }

    /** Returns the download URL for OpenJDK 27 (or Liberica fallback) on [os]/[arch]. */
    public fun downloadUrl(
        os: OS,
        arch: Arch,
    ): String =
        when {
            os == OS.MacOS && arch == Arch.X64 -> LIBERICA_27_MACOS_X64_URL
            os == OS.Windows && arch == Arch.Arm64 -> LIBERICA_27_WINDOWS_AARCH64_URL
            else -> "$OPENJDK_27_DOWNLOAD_BASE/${artifactName(os, arch)}"
        }

    /** Returns the stable cache directory name for [request]. */
    public fun installationId(request: NucleusJdkToolchainRequest): String {
        val vendor =
            if (usesLibericaFallback(request.os, request.arch)) {
                LIBERICA_27_INSTALL_ID
            } else {
                OPENJDK_27_INSTALL_ID
            }
        return "$vendor-${request.os.id}-${archToken(request.arch)}"
    }

    /** True when [os]/[arch] requires BellSoft Liberica instead of Oracle OpenJDK. */
    public fun usesLibericaFallback(
        os: OS,
        arch: Arch,
    ): Boolean =
        (os == OS.MacOS && arch == Arch.X64) ||
            (os == OS.Windows && arch == Arch.Arm64)

    /** Returns the OpenJDK architecture token (`x64` or `aarch64`) for [arch]. */
    public fun archToken(arch: Arch): String =
        when (arch) {
            Arch.X64 -> "x64"
            Arch.Arm64 -> "aarch64"
        }

    private fun artifactName(
        os: OS,
        arch: Arch,
    ): String {
        val ext = if (os == OS.Windows) "zip" else "tar.gz"
        return "openjdk-${OPENJDK_27_FEATURE}_${os.id}-${archToken(arch)}_bin.$ext"
    }

    private fun libericaSha1(
        os: OS,
        arch: Arch,
    ): String =
        when {
            os == OS.MacOS && arch == Arch.X64 -> LIBERICA_27_MACOS_X64_SHA1
            os == OS.Windows && arch == Arch.Arm64 -> LIBERICA_27_WINDOWS_AARCH64_SHA1
            else -> error("No Liberica pin for ${os.id}-${archToken(arch)}")
        }

    private fun environmentOverride(logger: NucleusLogger): File? {
        val env = System.getenv(ENV_JDK_HOME)?.takeIf { it.isNotBlank() } ?: return null
        val root = File(env)
        val home = root.resolve("Contents/Home").takeIf { it.isDirectory } ?: root
        if (javaBinary(home) == null) {
            logger.warn(
                "[nucleusOptimization] $ENV_JDK_HOME is set to $env but contains no bin/java — ignoring it",
            )
            return null
        }
        val feature = javaFeatureVersion(home)
        if (feature != OPENJDK_27_FEATURE) {
            logger.warn(
                "[nucleusOptimization] $ENV_JDK_HOME ($home) is JDK $feature, expected " +
                    "$OPENJDK_27_FEATURE — ignoring it and downloading OpenJDK $OPENJDK_27_FEATURE",
            )
            return null
        }
        logger.lifecycle("[nucleusOptimization] Using $ENV_JDK_HOME toolchain: $home")
        return home
    }

    private fun javaFeatureVersion(javaHome: File): Int? {
        val release = javaHome.resolve("release")
        if (!release.isFile) return null
        val raw =
            release
                .readLines()
                .firstOrNull { it.startsWith("JAVA_VERSION=") }
                ?.substringAfter("JAVA_VERSION=")
                ?.trim('"')
                ?: return null
        return raw.takeWhile { it.isDigit() }.toIntOrNull()
    }

    private fun readMarker(installDir: File): File? {
        val marker = File(installDir, MARKER_FILE)
        if (!marker.isFile) return null
        val home = File(installDir, marker.readText().trim())
        return home.takeIf { it.isDirectory && javaBinary(it) != null }
    }

    private fun downloadAndInstall(
        request: NucleusJdkToolchainRequest,
        id: String,
        installDir: File,
        exec: ProcessExecutor,
        logger: NucleusLogger,
    ): File {
        val url = downloadUrl(request.os, request.arch)
        val description =
            if (usesLibericaFallback(request.os, request.arch)) {
                "Liberica JDK $OPENJDK_27_FEATURE (${request.os.id}-${archToken(request.arch)})"
            } else {
                "OpenJDK $OPENJDK_27_FEATURE+$OPENJDK_27_BUILD " +
                    "(${request.os.id}-${archToken(request.arch)})"
            }
        logger.lifecycle("[nucleusOptimization] Downloading $description from $url")
        val archive = File(request.installBaseDir, "$id.download")
        val extractDir = File(request.installBaseDir, "$id.extract")
        try {
            download(url, archive)
            verifyChecksum(archive, url, request, logger)

            extractDir.deleteRecursively()
            ToolchainDownloads.extract(archive, extractDir, exec)

            val topDir =
                extractDir.listFiles()?.singleOrNull { it.isDirectory }
                    ?: error("Unexpected archive layout for $url: expected a single top-level directory")
            val homeRelative =
                if (topDir.resolve("Contents/Home").isDirectory) {
                    "${topDir.name}/Contents/Home"
                } else {
                    topDir.name
                }
            checkNotNull(javaBinary(File(extractDir, homeRelative))) {
                "Downloaded toolchain $description contains no bin/java ($topDir)"
            }

            installDir.deleteRecursively()
            installDir.mkdirs()
            Files.move(
                topDir.toPath(),
                installDir.toPath().resolve(topDir.name),
                StandardCopyOption.ATOMIC_MOVE,
            )
            File(installDir, MARKER_FILE).writeText(homeRelative)

            val home = File(installDir, homeRelative)
            logger.lifecycle("[nucleusOptimization] $description installed to $home")
            return home
        } finally {
            archive.delete()
            extractDir.deleteRecursively()
        }
    }

    private fun javaBinary(home: File): File? =
        listOf("java", "java.exe")
            .map { home.resolve("bin/$it") }
            .firstOrNull { it.isFile }

    private fun verifyChecksum(
        archive: File,
        url: String,
        request: NucleusJdkToolchainRequest,
        logger: NucleusLogger,
    ) {
        if (usesLibericaFallback(request.os, request.arch)) {
            ToolchainDownloads.verifyChecksum(archive, url, "SHA-1", libericaSha1(request.os, request.arch))
            return
        }
        val sha256Url = "$url.sha256"
        val expected =
            ToolchainDownloads.fetchOptionalChecksum(sha256Url, "[nucleusOptimization]", logger) ?: return
        ToolchainDownloads.verifyChecksum(archive, sha256Url, "SHA-256", expected)
    }

    private fun download(
        url: String,
        dest: File,
    ) {
        try {
            ToolchainDownloads.download(url, dest)
        } catch (e: IOException) {
            throw IOException("Failed to download JDK $OPENJDK_27_FEATURE from $url: ${e.message}", e)
        }
    }
}
