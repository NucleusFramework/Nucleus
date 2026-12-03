package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.MacOSConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.EmbeddedResources
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import java.io.File

/** OS-specific post-processing applied to a freshly built `jpackage` app-image. */
internal object AppImagePostProcessor {
    fun run(
        request: AppImageRequest,
        appDir: File,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        val dist = request.config.application.nativeDistributions
        when (OsUtils.currentOs) {
            HostOs.MacOS -> postProcessMacOs(dist.macOS, request, appDir, logger, runner)
            HostOs.Windows -> postProcessWindows(dist.windows.cRuntimeDlls, appDir, logger)
            HostOs.Linux -> Unit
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
            val src = FileUtils.resolvePath(request.projectDir, prof)
            if (src.isFile) src.copyTo(appDir.resolve("Contents/embedded.provisionprofile"), overwrite = true)
        }
        patchMacSdkVersion(mac, appDir, runner)
        signMacBundle(mac, request, appDir, logger, runner)
    }

    private fun writeMacLaunchAgents(
        mac: MacOSConfig,
        appDir: File,
    ) {
        if (mac.launchAgents.isEmpty()) return
        val agentsDir = appDir.resolve("Contents/Library/LaunchAgents").apply { mkdirs() }
        val doctype =
            "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" " +
                "\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">"
        for (agent in mac.launchAgents) {
            val plist =
                buildString {
                    appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
                    appendLine(doctype)
                    appendLine("""<plist version="1.0"><dict>""")
                    appendLine("  <key>Label</key><string>${agent.label}</string>")
                    if (agent.programArguments.isNotEmpty()) {
                        appendLine("  <key>ProgramArguments</key><array>")
                        agent.programArguments.forEach { appendLine("    <string>$it</string>") }
                        appendLine("  </array>")
                    }
                    if (agent.runAtLoad) appendLine("  <key>RunAtLoad</key><true/>")
                    if (agent.keepAlive) appendLine("  <key>KeepAlive</key><true/>")
                    agent.startInterval?.let { appendLine("  <key>StartInterval</key><integer>$it</integer>") }
                    appendLine("</dict></plist>")
                }
            agentsDir.resolve("${agent.label}.plist").writeText(plist)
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
            val src = FileUtils.resolvePath(projectDir, ext.path)
            if (src.isDirectory) {
                FileUtils.copyTree(src, plugInsDir.resolve(src.name))
            }
        }
    }

    private fun patchMacSdkVersion(
        mac: MacOSConfig,
        appDir: File,
        runner: ProcessRunner,
    ) {
        val vtool = OsUtils.findInPath("vtool") ?: return
        val sdkVer = mac.macOsSdkVersion?.takeIf { it.isNotBlank() } ?: return
        val minOs = mac.minimumSystemVersion ?: "12.0"
        val launcherBin =
            appDir.resolve("Contents/MacOS").listFiles()?.firstOrNull { it.isFile && it.canExecute() } ?: return
        runner.run(
            ProcessSpec(
                executable = vtool,
                args =
                    listOf(
                        "-set-build-version",
                        "macos",
                        minOs,
                        sdkVer,
                        "-replace",
                        "-output",
                        launcherBin.absolutePath,
                        launcherBin.absolutePath,
                    ),
                checkExitCode = false,
                logMode = LogMode.OnlyWhenVerbose,
            ),
        )
    }

    private fun signMacBundle(
        mac: MacOSConfig,
        request: AppImageRequest,
        appDir: File,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        val codesign = OsUtils.findInPath("codesign") ?: return
        if (!mac.signing.sign && !request.sandboxed) return
        val identity = mac.signing.identity?.takeIf { it.isNotBlank() } ?: "-"
        val defaultEnt =
            if (request.sandboxed) {
                EmbeddedResources.DEFAULT_SANDBOX_ENTITLEMENTS
            } else {
                EmbeddedResources.DEFAULT_ENTITLEMENTS
            }
        val entFile =
            mac.entitlementsFile?.let { FileUtils.resolvePath(request.projectDir, it) }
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
        val system32 = File(System.getenv("SystemRoot") ?: "C:\\Windows", "System32")
        for (dll in cRuntimeDlls) {
            val src = system32.resolve(dll)
            if (src.isFile) {
                src.copyTo(appDir.resolve(dll), overwrite = true)
            } else {
                logger.warn("Requested C-Runtime DLL '$dll' not found in ${system32.absolutePath}")
            }
        }
    }
}
