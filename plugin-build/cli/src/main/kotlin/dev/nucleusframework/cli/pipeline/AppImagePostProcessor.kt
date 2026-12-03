package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.MacOSConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.EmbeddedResources
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.desktop.application.internal.LaunchAgentPlistGenerator
import dev.nucleusframework.desktop.application.internal.MsvcRedistLocator
import dev.nucleusframework.desktop.application.internal.files.copyTree
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.desktop.application.internal.patchMachOBuildVersion
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.findExecutableInPath
import java.io.File

/** OS-specific post-processing applied to a freshly built `jpackage` app-image, delegating to `:core`. */
internal object AppImagePostProcessor {
    fun run(
        request: AppImageRequest,
        appDir: File,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        val dist = request.config.application.nativeDistributions
        when (currentOS) {
            OS.MacOS -> postProcessMacOs(dist.macOS, request, appDir, logger, runner)
            OS.Windows -> postProcessWindows(dist.windows.cRuntimeDlls, appDir, logger)
            OS.Linux -> Unit
        }
    }

    private fun postProcessMacOs(
        mac: MacOSConfig,
        request: AppImageRequest,
        appDir: File,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        writeMacLaunchAgents(mac, appDir)
        embedMacAppExtensions(mac, request.projectDir, appDir)
        mac.provisioningProfile?.takeIf { it.isNotBlank() }?.let { prof ->
            val src = resolvePath(request.projectDir, prof)
            if (src.isFile) src.copyTo(appDir.resolve("Contents/embedded.provisionprofile"), overwrite = true)
        }
        patchMacSdkVersion(mac, appDir, logger)
        signMacBundle(mac, request, appDir, logger, runner)
    }

    private fun writeMacLaunchAgents(
        mac: MacOSConfig,
        appDir: File,
    ) {
        if (mac.launchAgents.isEmpty()) return
        val agentsDir = appDir.resolve("Contents/Library/LaunchAgents")
        val packageName = mac.packageName ?: appDir.name.removeSuffix(".app")
        for (agent in mac.launchAgents) {
            LaunchAgentPlistGenerator.generate(CoreBridge.toCoreLaunchAgentSpec(agent), agentsDir, packageName)
        }
    }

    private fun embedMacAppExtensions(
        mac: MacOSConfig,
        projectDir: File,
        appDir: File,
    ) {
        if (mac.appExtensions.isEmpty()) return
        val plugInsDir = appDir.resolve("Contents/PlugIns").apply { mkdirs() }
        for (ext in mac.appExtensions) {
            val src = resolvePath(projectDir, ext.path)
            if (src.isDirectory) {
                copyTree(src, plugInsDir.resolve(src.name))
            }
        }
    }

    private fun patchMacSdkVersion(
        mac: MacOSConfig,
        appDir: File,
        logger: CliLogger,
    ) {
        val sdkVer = mac.macOsSdkVersion?.takeIf { it.isNotBlank() } ?: return
        val minOs = mac.minimumSystemVersion ?: "12.0"
        val launcherBin =
            appDir.resolve("Contents/MacOS").listFiles()?.firstOrNull { it.isFile && it.canExecute() } ?: return
        patchMachOBuildVersion(launcherBin, minOs, sdkVer, logger)
    }

    private fun signMacBundle(
        mac: MacOSConfig,
        request: AppImageRequest,
        appDir: File,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        val codesign = findExecutableInPath("codesign") ?: return
        if (!mac.signing.sign && !request.sandboxed) return
        val identity = mac.signing.identity?.takeIf { it.isNotBlank() } ?: "-"
        val defaultEnt =
            if (request.sandboxed) {
                EmbeddedResources.DEFAULT_SANDBOX_ENTITLEMENTS
            } else {
                EmbeddedResources.DEFAULT_ENTITLEMENTS
            }
        val entFile =
            mac.entitlementsFile?.let { resolvePath(request.projectDir, it) }
                ?: EmbeddedResources.extractTo(defaultEnt, request.inputs.workDir.resolve("entitlements.plist"))
        val signArgs =
            mutableListOf("--force", "--deep", "--sign", identity, "--entitlements", entFile.absolutePath)
        if (identity != "-") signArgs += listOf("--options", "runtime", "--timestamp")
        signArgs += appDir.absolutePath
        logger.info("Signing macOS bundle with identity '$identity'")
        runner.run(ProcessSpec(executable = codesign, args = signArgs, logMode = LogMode.OnlyWhenVerbose))
    }

    private fun postProcessWindows(
        cRuntimeDlls: List<String>,
        appDir: File,
        logger: CliLogger,
    ) {
        if (cRuntimeDlls.isEmpty()) return
        MsvcRedistLocator.bundleIntoAppImage(appDir.parentFile ?: appDir, cRuntimeDlls, logger)
    }
}
