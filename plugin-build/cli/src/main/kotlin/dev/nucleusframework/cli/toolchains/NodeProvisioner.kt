package dev.nucleusframework.cli.toolchains

import dev.nucleusframework.cli.config.NodeJsConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.EmbeddedResources
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.HostArch
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.NucleusCliException
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.cli.core.cliFail
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/** Resolved Node.js + npm executable pair. */
data class NodeToolchain(
    val node: File,
    val npm: File,
)

/**
 * Resolves Node.js (custom path, `NUCLEUS_NODE_HOME`, system PATH, or auto-downloaded from
 * `nodejs.org/dist` verified with `SHASUMS256.txt`) and provisions the pinned `electron-builder`
 * toolchain from the embedded `package-lock.json`.
 */
internal object NodeProvisioner {
    private const val MIN_NODE_MAJOR = 18
    private const val NODE_HOME_ENV = "NUCLEUS_NODE_HOME"
    private val json = Json { ignoreUnknownKeys = true }

    /** Resolves a usable Node.js + npm pair according to [config]. */
    fun resolveNode(
        config: NodeJsConfig,
        logger: CliLogger,
        runner: ProcessRunner,
    ): NodeToolchain {
        // 1. Explicit customPath
        config.customPath?.takeIf { it.isNotBlank() }?.let { custom ->
            val dir = File(custom)
            val pair = if (dir.isDirectory) nodePairInDir(dir) else nodePairFromBinary(dir)
            if (pair != null) {
                validateNodeVersion(pair.node, runner)
                return pair
            }
            throw NucleusCliException("Configured nodeJs.customPath is not a valid Node installation: $custom")
        }

        // 2. NUCLEUS_NODE_HOME environment variable
        System.getenv(NODE_HOME_ENV)?.takeIf { it.isNotBlank() }?.let { envHome ->
            nodePairInDir(File(envHome))?.let { pair ->
                validateNodeVersion(pair.node, runner)
                return pair
            }
        }

        // 3. System PATH (fast path when Node 18+ is already installed)
        val systemNode = OsUtils.findInPath("node")
        val systemNpm = OsUtils.findInPath("npm")
        if (systemNode != null && systemNpm != null) {
            val major = probeNodeMajor(systemNode, runner)
            if (major >= MIN_NODE_MAJOR) {
                logger.debug("Using system Node.js v$major at ${systemNode.absolutePath}")
                return NodeToolchain(systemNode, systemNpm)
            }
        }

        // 4. Cached / auto-downloaded Node.js
        if (!config.autoDownload) {
            throw NucleusCliException(
                "Node.js $MIN_NODE_MAJOR+ was not found on PATH and nodeJs.autoDownload is false",
            )
        }
        return provisionNode(config, logger, runner)
    }

    /**
     * Provisions the pinned `electron-builder` CLI into a lockfile-hashed cache directory via
     * `npm ci --ignore-scripts`, returning the path to `node_modules/electron-builder/cli.js`.
     */
    fun ensureElectronBuilderCli(
        node: NodeToolchain,
        logger: CliLogger,
        runner: ProcessRunner,
    ): File {
        val pkgJson = EmbeddedResources.readBytes(EmbeddedResources.ELECTRON_BUILDER_PACKAGE_JSON)
        val pkgLock = EmbeddedResources.readBytes(EmbeddedResources.ELECTRON_BUILDER_PACKAGE_LOCK)
        val lockHash = FileUtils.sha256Hex(pkgJson + pkgLock).take(LOCK_HASH_PREFIX_LEN)
        val toolDir = CachePaths.electronBuilderDir(lockHash)
        val cliJs = toolDir.resolve("node_modules/electron-builder/cli.js")
        val marker = toolDir.resolve(".installed-$lockHash")

        if (cliJs.isFile && marker.isFile) {
            logger.debug("Using cached electron-builder toolchain at ${toolDir.absolutePath}")
            return cliJs
        }

        logger.lifecycle("Provisioning pinned electron-builder toolchain into ${toolDir.absolutePath}")
        toolDir.mkdirs()
        toolDir.resolve("package.json").writeBytes(pkgJson)
        toolDir.resolve("package-lock.json").writeBytes(pkgLock)

        val env =
            mapOf(
                "PATH" to "${node.node.parentFile.absolutePath}${File.pathSeparator}${System.getenv("PATH").orEmpty()}",
            )
        runner.run(
            ProcessSpec(
                executable = node.npm,
                args = listOf("ci", "--ignore-scripts", "--no-audit", "--no-fund"),
                workingDir = toolDir,
                environment = env,
                logMode = LogMode.OnlyWhenVerbose,
            ),
        )
        if (!cliJs.isFile) {
            throw NucleusCliException("electron-builder CLI not found after npm ci at ${cliJs.absolutePath}")
        }
        marker.writeText(lockHash)
        return cliJs
    }

    private fun provisionNode(
        config: NodeJsConfig,
        logger: CliLogger,
        runner: ProcessRunner,
    ): NodeToolchain {
        val baseDir = CachePaths.nodeDir(config.installDir)
        val osToken =
            when (OsUtils.currentOs) {
                HostOs.Linux -> "linux"
                HostOs.MacOS -> "darwin"
                HostOs.Windows -> "win"
            }
        val archToken = if (OsUtils.currentArch == HostArch.Arm64) "arm64" else "x64"
        val slotDir = baseDir.resolve("node-${config.version}-$osToken-$archToken")
        val marker = slotDir.resolve(".nucleus-home")
        if (marker.isFile) {
            nodePairInDir(File(marker.readText().trim()))?.let { return it }
        }

        val resolvedVersion = resolveNodeVersion(config.version)
        val ext = if (OsUtils.currentOs == HostOs.Windows) "zip" else "tar.gz"
        val fileName = "node-v$resolvedVersion-$osToken-$archToken.$ext"
        val baseUrl = "https://nodejs.org/dist/v$resolvedVersion"
        val shasums = HttpDownloader.fetchText("$baseUrl/SHASUMS256.txt")
        val expectedSha =
            shasums
                .lineSequence()
                .firstOrNull { it.trim().endsWith(" $fileName") || it.trim().endsWith("  $fileName") }
                ?.trim()
                ?.substringBefore(' ')
                ?: cliFail("Could not find SHA-256 entry for $fileName in $baseUrl/SHASUMS256.txt")

        logger.lifecycle("Auto-provisioning Node.js v$resolvedVersion ($osToken/$archToken)")
        slotDir.mkdirs()
        val archive = slotDir.resolve(fileName)
        HttpDownloader.downloadFile("$baseUrl/$fileName", archive, logger, expectedSha256 = expectedSha)
        val unpackDir = slotDir.resolve("unpacked")
        HttpDownloader.extractArchive(archive, unpackDir, runner)
        archive.delete()

        val home =
            unpackDir.listFiles()?.firstOrNull { it.isDirectory && nodePairInDir(it) != null }
                ?: cliFail("Could not locate Node.js home inside ${unpackDir.absolutePath}")
        marker.writeText(home.absolutePath)
        return nodePairInDir(home)
            ?: cliFail("Node.js binaries disappeared from ${home.absolutePath}")
    }

    private fun resolveNodeVersion(spec: String): String {
        val cleaned = spec.trim().removePrefix("v")
        if (Regex("""^\d+\.\d+\.\d+$""").matches(cleaned)) return cleaned
        val index = json.parseToJsonElement(HttpDownloader.fetchText("https://nodejs.org/dist/index.json")).jsonArray
        val match =
            index.firstOrNull { elem ->
                val obj = elem.jsonObject
                val v = obj["version"]?.jsonPrimitive?.content?.removePrefix("v") ?: return@firstOrNull false
                if (cleaned.equals("lts", ignoreCase = true)) {
                    val lts = obj["lts"]?.jsonPrimitive?.content
                    lts != null && lts != "false"
                } else {
                    v.startsWith("$cleaned.")
                }
            } ?: throw NucleusCliException("No Node.js release matching '$spec' found at nodejs.org")
        val resolved =
            match.jsonObject["version"]?.jsonPrimitive?.content
                ?: throw NucleusCliException("Malformed nodejs.org index entry")
        return resolved.removePrefix("v")
    }

    private fun nodePairInDir(dir: File): NodeToolchain? {
        val candidates =
            if (OsUtils.currentOs == HostOs.Windows) {
                listOf(dir.resolve("node.exe") to dir.resolve("npm.cmd"))
            } else {
                listOf(
                    dir.resolve("bin/node") to dir.resolve("bin/npm"),
                    dir.resolve("node") to dir.resolve("npm"),
                )
            }
        return candidates
            .firstOrNull { (n, m) -> n.isFile && m.isFile }
            ?.let { (n, m) -> NodeToolchain(n, m) }
    }

    private fun nodePairFromBinary(nodeBin: File): NodeToolchain? {
        if (!nodeBin.isFile) return null
        val npmName = if (OsUtils.currentOs == HostOs.Windows) "npm.cmd" else "npm"
        val npmBin = nodeBin.parentFile?.resolve(npmName)?.takeIf { it.isFile } ?: OsUtils.findInPath("npm")
        return npmBin?.let { NodeToolchain(nodeBin, it) }
    }

    private fun validateNodeVersion(
        node: File,
        runner: ProcessRunner,
    ) {
        val major = probeNodeMajor(node, runner)
        if (major < MIN_NODE_MAJOR) {
            throw NucleusCliException("Node.js $MIN_NODE_MAJOR+ is required, found v$major at ${node.absolutePath}")
        }
    }

    private const val LOCK_HASH_PREFIX_LEN = 16

    private fun probeNodeMajor(
        node: File,
        runner: ProcessRunner,
    ): Int {
        val spec =
            ProcessSpec(
                executable = node,
                args = listOf("--version"),
                checkExitCode = false,
                logMode = LogMode.Never,
            )
        val res = runner.run(spec)
        if (res.exitCode != 0) return 0
        return res.stdout.trim().removePrefix("v").substringBefore('.').toIntOrNull() ?: 0
    }
}
