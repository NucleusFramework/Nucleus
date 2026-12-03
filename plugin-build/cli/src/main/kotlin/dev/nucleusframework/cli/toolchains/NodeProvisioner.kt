package dev.nucleusframework.cli.toolchains

import dev.nucleusframework.cli.config.NodeJsConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.NucleusCliException
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.desktop.application.internal.NODE_HOME_ENV
import dev.nucleusframework.desktop.application.internal.NodeToolchainProvisioner
import dev.nucleusframework.desktop.application.internal.NodeToolchainRequest
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.findExecutableInPath
import java.io.File

/** Resolved Node.js + npm executable pair. */
data class NodeToolchain(
    val node: File,
    val npm: File,
)

/**
 * Resolves Node.js (custom path, `NUCLEUS_NODE_HOME`, system PATH, or auto-provisioned via
 * `:core`'s [NodeToolchainProvisioner]).
 */
internal object NodeProvisioner {
    private const val MIN_NODE_MAJOR = 18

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
        val systemNode = findExecutableInPath("node")
        val systemNpm = findExecutableInPath("npm")
        if (systemNode != null && systemNpm != null) {
            val major = probeNodeMajor(systemNode, runner)
            if (major >= MIN_NODE_MAJOR) {
                logger.debug("Using system Node.js v$major at ${systemNode.absolutePath}")
                return NodeToolchain(systemNode, systemNpm)
            }
        }

        // 4. Cached / auto-downloaded Node.js via :core's NodeToolchainProvisioner
        if (!config.autoDownload) {
            throw NucleusCliException(
                "Node.js $MIN_NODE_MAJOR+ was not found on PATH and nodeJs.autoDownload is false",
            )
        }
        val installation =
            NodeToolchainProvisioner.provision(
                request =
                    NodeToolchainRequest(
                        version = config.version,
                        os = currentOS,
                        arch = currentArch,
                        installBaseDir = CachePaths.nodeDir(config.installDir),
                    ),
                exec = CoreBridge.asCoreExec(runner),
                logger = logger,
            )
        return NodeToolchain(node = installation.node, npm = installation.npm)
    }

    private fun nodePairInDir(dir: File): NodeToolchain? =
        NodeToolchainProvisioner
            .installationAt(dir)
            ?.takeIf { it.node.isFile && it.npm.isFile }
            ?.let { NodeToolchain(it.node, it.npm) }

    private fun nodePairFromBinary(nodeBin: File): NodeToolchain? {
        if (!nodeBin.isFile) return null
        val npmName = if (currentOS == OS.Windows) "npm.cmd" else "npm"
        val npmBin = nodeBin.parentFile?.resolve(npmName)?.takeIf { it.isFile } ?: findExecutableInPath("npm")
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
        return NodeToolchainProvisioner.majorOf(res.stdout.trim()) ?: 0
    }
}
