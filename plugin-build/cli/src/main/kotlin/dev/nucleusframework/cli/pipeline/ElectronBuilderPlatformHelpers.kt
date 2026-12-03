package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.DistributionsConfig
import dev.nucleusframework.cli.config.TargetFormat
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.EmbeddedResources
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import net.coobird.thumbnailator.Thumbnails
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

private val POLKIT_FORMATS = setOf(TargetFormat.Deb, TargetFormat.Rpm, TargetFormat.Pacman)
private const val ICON_16 = 16
private const val ICON_32 = 32
private const val ICON_48 = 48
private const val ICON_64 = 64
private const val ICON_128 = 128
private const val ICON_256 = 256
private const val ICON_512 = 512
private val LINUX_ICON_SIZES = listOf(ICON_16, ICON_32, ICON_48, ICON_64, ICON_128, ICON_256, ICON_512)
private const val POLKIT_ACTIONS_DIR = "/usr/share/polkit-1/actions"
private const val POLKIT_PAYLOAD_DIR = "resources/polkit-actions"

/** Platform-specific asset preparation and post-packaging helpers for [ElectronBuilderEngine]. */
internal object ElectronBuilderPlatformHelpers {
    fun stageWorkingAppDir(
        request: PackageFormatRequest,
        sourceAppDir: File,
        packageName: String,
        executableName: String,
        logger: CliLogger,
    ): File {
        val dist = request.config.application.nativeDistributions
        val workingRoot = FileUtils.cleanDir(request.outputDir.resolve(".app-image"))
        val workingName =
            if (OsUtils.currentOs == HostOs.MacOS && !dist.macOS.bundleName.isNullOrBlank()) {
                "${dist.macOS.bundleName}.app"
            } else {
                sourceAppDir.name
            }
        val workingAppDir = workingRoot.resolve(workingName)
        FileUtils.copyTree(sourceAppDir, workingAppDir)
        workingAppDir.resolve("resources").mkdirs()
        bundlePolkitPolicies(workingAppDir, dist, request.targetFormat)
        bundleFlathubMetadata(workingAppDir, dist, request.baseDir, request.targetFormat, executableName, logger)
        ensureLinuxExecutableAlias(workingAppDir, packageName, executableName, logger)
        ElectronBuilderEngine.injectExecutableType(workingAppDir, request.targetFormat, logger)
        return workingAppDir
    }

    fun ensureLinuxExecutableAlias(
        appDir: File,
        packageName: String,
        executableName: String,
        logger: CliLogger,
    ) {
        if (OsUtils.currentOs != HostOs.Linux) return
        val jpackageLauncher = appDir.resolve("bin/$packageName").takeIf { it.isFile }
        val graalLauncher =
            if (jpackageLauncher == null) {
                appDir.listFiles()?.firstOrNull { it.isFile && it.canExecute() && !it.name.endsWith(".so") }
            } else {
                null
            }
        val launcher = jpackageLauncher ?: graalLauncher ?: return
        val relPath = FileUtils.normalizeSlashes(launcher.relativeTo(appDir).path)
        val aliasFile = appDir.resolve(executableName)
        if (aliasFile.exists()) return

        val script =
            buildString {
                appendLine("#!/usr/bin/env sh")
                appendLine("SCRIPT=\"\$0\"")
                appendLine("while [ -L \"\$SCRIPT\" ]; do")
                appendLine("  TARGET=\"\$(readlink \"\$SCRIPT\")\"")
                appendLine("  case \"\$TARGET\" in")
                appendLine("    /*) SCRIPT=\"\$TARGET\" ;;")
                appendLine("    *) SCRIPT=\"\$(dirname \"\$SCRIPT\")/\$TARGET\" ;;")
                appendLine("  esac")
                appendLine("done")
                appendLine("DIR=\"\$(cd \"\$(dirname \"\$SCRIPT\")\" && pwd)\"")
                appendLine("for arg in \"\$@\"; do")
                appendLine("  shift")
                appendLine("  [ \"\$arg\" = \"--no-sandbox\" ] && continue")
                appendLine("  set -- \"\$@\" \"\$arg\"")
                appendLine("done")
                appendLine("exec \"\$DIR/$relPath\" \"\$@\"")
            }
        aliasFile.writeText(script)
        aliasFile.setReadable(true, false)
        aliasFile.setExecutable(true, false)
        logger.debug("Created Linux launcher alias: ${aliasFile.name} -> $relPath")
    }

    fun bundlePolkitPolicies(
        appDir: File,
        dist: DistributionsConfig,
        format: TargetFormat,
    ) {
        if (OsUtils.currentOs != HostOs.Linux || format !in POLKIT_FORMATS) return
        val actions = dist.linux.polkitActions
        if (actions.isEmpty()) return
        val dir = appDir.resolve(POLKIT_PAYLOAD_DIR).apply { mkdirs() }
        for (action in actions) {
            dir.resolve("${action.id}.policy").writeText(ElectronBuilderEngine.renderPolkitXml(action))
        }
    }

    fun bundleFlathubMetadata(
        appDir: File,
        dist: DistributionsConfig,
        baseDir: File,
        format: TargetFormat,
        executableName: String,
        logger: CliLogger,
    ) {
        if (OsUtils.currentOs != HostOs.Linux || format != TargetFormat.Tar) return
        val spec = FlathubEngine.resolveSpec(dist, executableName) ?: return
        val problems = FlathubEngine.validateSpec(spec)
        if (problems.isNotEmpty()) {
            logger.warn("Flathub metadata skipped due to validation issues: ${problems.joinToString("; ")}")
            return
        }
        val iconBytes = FlathubEngine.resolveIconBytes(dist, baseDir)
        for ((relPath, bytes) in FlathubEngine.archiveFiles(spec, iconBytes)) {
            val target = appDir.resolve(relPath)
            target.parentFile?.mkdirs()
            target.writeBytes(bytes)
        }
        logger.debug("Injected Flathub share/ metadata into tar.gz payload for ${spec.appId}")
    }

    fun prepareLinuxIconSet(
        dist: DistributionsConfig,
        baseDir: File,
        outputDir: File,
    ): File? {
        if (OsUtils.currentOs != HostOs.Linux) return null
        val configured = dist.linux.iconFile?.let { FileUtils.resolvePath(baseDir, it) }
        val sourceBytes =
            if (configured != null && configured.isFile) {
                configured.readBytes()
            } else {
                EmbeddedResources.readBytes(EmbeddedResources.DEFAULT_ICON_LINUX)
            }
        val sourceImg = ImageIO.read(sourceBytes.inputStream()) ?: return configured
        val iconDir = outputDir.resolve(".nucleus-icons").apply { mkdirs() }
        for (size in LINUX_ICON_SIZES) {
            val resized =
                Thumbnails
                    .of(sourceImg)
                    .forceSize(size, size)
                    .imageType(BufferedImage.TYPE_INT_ARGB)
                    .asBufferedImage()
            ImageIO.write(resized, "png", iconDir.resolve("${size}x$size.png"))
        }
        return iconDir
    }

    fun resolveWindowsIcon(
        dist: DistributionsConfig,
        baseDir: File,
        outputDir: File,
    ): File? {
        if (OsUtils.currentOs != HostOs.Windows) return null
        dist.windows.iconFile?.let { path ->
            val f = FileUtils.resolvePath(baseDir, path)
            if (f.isFile) return f
        }
        return EmbeddedResources.extractTo(
            EmbeddedResources.DEFAULT_ICON_WINDOWS,
            outputDir.resolve(".nucleus-default-icon.ico"),
        )
    }

    fun prepareLinuxScripts(
        dist: DistributionsConfig,
        baseDir: File,
        outputDir: File,
        format: TargetFormat,
    ): Pair<File?, File?> {
        if (OsUtils.currentOs != HostOs.Linux || format !in POLKIT_FORMATS) return null to null
        val actions = dist.linux.polkitActions
        val userAfterInstall = dist.linux.afterInstall?.let { FileUtils.resolvePath(baseDir, it) }?.takeIf { it.isFile }
        val userAfterRemove = dist.linux.afterRemove?.let { FileUtils.resolvePath(baseDir, it) }?.takeIf { it.isFile }

        val afterInstallFile =
            if (actions.isNotEmpty() || userAfterInstall != null) {
                val f = outputDir.resolve("after-install-nucleus.tpl")
                val script =
                    buildString {
                        appendLine("#!/bin/bash")
                        appendLine(
                            "ln -sf '/opt/\${sanitizedProductName}/\${executable}' " +
                                "'/usr/bin/\${executable}' || true",
                        )
                        appendLine(
                            "if hash update-desktop-database 2>/dev/null; then " +
                                "update-desktop-database /usr/share/applications || true; fi",
                        )
                        if (actions.isNotEmpty()) {
                            appendLine("mkdir -p '$POLKIT_ACTIONS_DIR'")
                            for (a in actions) {
                                appendLine(
                                    "install -m 0644 '/opt/\${sanitizedProductName}/$POLKIT_PAYLOAD_DIR/" +
                                        "${a.id}.policy' '$POLKIT_ACTIONS_DIR/${a.id}.policy'",
                                )
                            }
                        }
                        userAfterInstall?.let { appendLine(it.readText()) }
                    }
                f.writeText(script)
                f
            } else {
                null
            }

        val afterRemoveFile =
            if (actions.isNotEmpty() || userAfterRemove != null) {
                val f = outputDir.resolve("after-remove-nucleus.tpl")
                val script =
                    buildString {
                        appendLine("#!/bin/bash")
                        if (actions.isNotEmpty()) {
                            val paths = actions.joinToString(" ") { "'$POLKIT_ACTIONS_DIR/${it.id}.policy'" }
                            appendLine("case \"\$1\" in")
                            appendLine("  upgrade|failed-upgrade|[1-9]|[1-9][0-9]) ;;")
                            appendLine("  *) rm -f $paths 2>/dev/null || true ;;")
                            appendLine("esac")
                        }
                        userAfterRemove?.let { appendLine(it.readText()) }
                    }
                f.writeText(script)
                f
            } else {
                null
            }

        return afterInstallFile to afterRemoveFile
    }

    fun prepareAppXAssets(
        dist: DistributionsConfig,
        baseDir: File,
        outputDir: File,
        format: TargetFormat,
        windowsIcon: File?,
    ): File? {
        if (OsUtils.currentOs != HostOs.Windows || format != TargetFormat.AppX) return null
        val appxDir = outputDir.resolve("build/appx").apply { mkdirs() }
        val appx = dist.windows.appx
        val logoMap =
            mapOf(
                "StoreLogo.png" to appx.storeLogo,
                "Square44x44Logo.png" to appx.square44x44Logo,
                "Square150x150Logo.png" to appx.square150x150Logo,
                "Wide310x150Logo.png" to appx.wide310x150Logo,
            )
        for ((name, path) in logoMap) {
            if (!path.isNullOrBlank()) {
                val src = FileUtils.resolvePath(baseDir, path)
                if (src.isFile) src.copyTo(appxDir.resolve(name), overwrite = true)
            }
        }
        if (windowsIcon != null && windowsIcon.isFile) {
            windowsIcon.copyTo(appxDir.resolve("icon.ico"), overwrite = true)
        }
        return if (dist.windows.widgets.enabled) {
            EmbeddedResources.extractTo(
                EmbeddedResources.APPX_WIDGETS_MANIFEST,
                outputDir.resolve("build/appx-widgets.xml"),
            )
        } else {
            null
        }
    }

    fun recompressDebWithXz(
        outputDir: File,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        val dpkgDeb = OsUtils.findInPath("dpkg-deb") ?: return
        val debs = outputDir.listFiles { f -> f.isFile && f.extension.equals("deb", ignoreCase = true) }.orEmpty()
        for (deb in debs) {
            val extractDir = outputDir.resolve(".deb-repack-${deb.nameWithoutExtension}")
            FileUtils.cleanDir(extractDir)
            try {
                runner.run(
                    ProcessSpec(
                        executable = dpkgDeb,
                        args = listOf("-R", deb.absolutePath, extractDir.absolutePath),
                        logMode = LogMode.Never,
                    ),
                )
                val repacked = outputDir.resolve("${deb.name}.xz-tmp")
                runner.run(
                    ProcessSpec(
                        executable = dpkgDeb,
                        args = listOf("-Zxz", "-b", extractDir.absolutePath, repacked.absolutePath),
                        logMode = LogMode.Never,
                    ),
                )
                repacked.copyTo(deb, overwrite = true)
                repacked.delete()
                logger.debug("Recompressed ${deb.name} with XZ payload compression")
            } finally {
                FileUtils.deleteRecursivelySafe(extractDir)
            }
        }
    }

    fun signLinuxArtifacts(
        outputDir: File,
        dist: DistributionsConfig,
        baseDir: File,
        format: TargetFormat,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        val signing = dist.linux.signing
        if (OsUtils.currentOs != HostOs.Linux || !signing.enabled) return
        val shouldSign =
            when (format) {
                TargetFormat.Deb -> signing.signDeb
                TargetFormat.Rpm -> signing.signRpm
                TargetFormat.AppImage -> signing.signAppImage
                else -> false
            }
        if (!shouldSign) return
        val gpg =
            OsUtils.findInPath("gpg") ?: run {
                logger.warn("gpg not found on PATH; skipping Linux package signing")
                return
            }
        signing.privateKeyFile?.let { keyPath ->
            val keyFile = FileUtils.resolvePath(baseDir, keyPath)
            if (keyFile.isFile) {
                runner.run(
                    ProcessSpec(
                        executable = gpg,
                        args = listOf("--batch", "--import", keyFile.absolutePath),
                        checkExitCode = false,
                        logMode = LogMode.Never,
                    ),
                )
            }
        }
        for (artifact in listPackagedArtifacts(outputDir)) {
            val args =
                buildList {
                    add("--batch")
                    add("--yes")
                    add("--armor")
                    add("--detach-sign")
                    signing.keyId?.takeIf { it.isNotBlank() }?.let { addAll(listOf("--local-user", it)) }
                    signing.passphrase?.takeIf { it.isNotBlank() }?.let {
                        addAll(listOf("--pinentry-mode", "loopback", "--passphrase", it))
                    }
                    add(artifact.absolutePath)
                }
            runner.run(ProcessSpec(executable = gpg, args = args, logMode = LogMode.OnlyWhenVerbose))
            logger.lifecycle("Signed ${artifact.name} -> ${artifact.name}.asc")
        }
    }
}
