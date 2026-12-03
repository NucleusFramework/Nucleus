package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.TargetFormat
import dev.nucleusframework.cli.core.FileUtils

/** Linux section builders for [ElectronBuilderConfigGenerator]. */
internal object ElectronBuilderLinuxSections {
    fun appendLinuxConfig(
        yaml: StringBuilder,
        ctx: ElectronBuilderConfigContext,
    ) {
        val linux = ctx.dist.linux
        yaml.appendLine("linux:")
        yaml.appendLine("  target:")
        yaml.appendLine("    - target: ${ctx.targetFormat.electronBuilderTarget}")
        yaml.appendLine("      arch: ${ctx.targetArch.id}")
        appendYamlIfNotNull(yaml, "  executableName", ctx.executableName)
        val icon = ctx.linuxIconOverride ?: linux.iconFile?.let { FileUtils.resolvePath(ctx.baseDir, it) }
        appendYamlIfNotNull(yaml, "  icon", icon?.absolutePath)
        appendYamlIfNotNull(
            yaml,
            "  category",
            linux.appImage.category ?: linux.appCategory.ifBlank { linux.menuGroup },
        )
        appendYamlIfNotNull(yaml, "  maintainer", linux.debMaintainer)
        appendYamlIfNotNull(yaml, "  vendor", ctx.dist.vendor)
        appendYamlIfNotNull(yaml, "  description", ctx.dist.description)
        appendYamlIfNotNull(yaml, "  synopsis", linux.appImage.synopsis)
        appendLinuxDesktopEntry(yaml, ctx)

        when (ctx.targetFormat) {
            TargetFormat.Deb -> appendLinuxFpmSection(yaml, "deb", ctx, rpmAutoAddDirs = false)
            TargetFormat.Rpm -> appendLinuxFpmSection(yaml, "rpm", ctx, rpmAutoAddDirs = true)
            TargetFormat.Pacman -> appendLinuxFpmSection(yaml, "pacman", ctx, rpmAutoAddDirs = false)
            TargetFormat.Snap -> appendSnapSection(yaml, ctx)
            TargetFormat.Flatpak -> appendFlatpakSection(yaml, ctx)
            else -> Unit
        }
    }

    private fun appendLinuxDesktopEntry(
        yaml: StringBuilder,
        ctx: ElectronBuilderConfigContext,
    ) {
        val entries = linkedMapOf<String, String>()
        val displayName = ctx.dist.linux.desktopEntryName ?: ctx.dist.appName
        displayName?.takeIf { it.isNotBlank() }?.let { entries["Name"] = it }
        (ctx.dist.linux.startupWMClass ?: ctx.startupWMClass)
            ?.takeIf { it.isNotBlank() }
            ?.let { entries["StartupWMClass"] = it }

        val mimeTypes =
            buildList {
                (ctx.dist.fileAssociations + ctx.dist.linux.fileAssociations)
                    .mapNotNull { it.mimeType.takeIf(String::isNotBlank) }
                    .forEach(::add)
                (ctx.dist.urlProtocols + ctx.dist.linux.urlProtocols)
                    .flatMap { it.schemes }
                    .map { "x-scheme-handler/$it" }
                    .forEach(::add)
            }.distinct()
        if (mimeTypes.isNotEmpty()) {
            entries["MimeType"] = mimeTypes.joinToString(";", postfix = ";")
        }
        if (entries.isEmpty()) return

        yaml.appendLine("  desktop:")
        yaml.appendLine("    entry:")
        for ((k, v) in entries) {
            yaml.appendLine("      \"${k.escapeYamlString()}\": \"${v.escapeYamlString()}\"")
        }
    }

    private fun appendLinuxFpmSection(
        yaml: StringBuilder,
        section: String,
        ctx: ElectronBuilderConfigContext,
        rpmAutoAddDirs: Boolean,
    ) {
        val linux = ctx.dist.linux
        yaml.appendLine("$section:")
        if (linux.depends.isNotEmpty()) {
            yaml.appendLine("  depends:")
            linux.depends.forEach { yaml.appendLine("    - \"${it.escapeYamlString()}\"") }
        }
        if (section == "deb" && linux.recommends.isNotEmpty()) {
            yaml.appendLine("  recommends:")
            linux.recommends.forEach { yaml.appendLine("    - \"${it.escapeYamlString()}\"") }
        }
        appendYamlIfNotNull(yaml, "  afterInstall", ctx.linuxAfterInstall?.absolutePath)
        appendYamlIfNotNull(yaml, "  afterRemove", ctx.linuxAfterRemove?.absolutePath)

        val fpm = mutableListOf<String>()
        if (rpmAutoAddDirs) fpm += "--rpm-auto-add-directories"
        linux.beforeInstall?.let {
            val f = FileUtils.resolvePath(ctx.baseDir, it)
            if (f.isFile) fpm += listOf("--before-install", f.absolutePath)
        }
        linux.beforeRemove?.let {
            val f = FileUtils.resolvePath(ctx.baseDir, it)
            if (f.isFile) fpm += listOf("--before-remove", f.absolutePath)
        }
        if (fpm.isNotEmpty()) {
            yaml.appendLine("  fpm:")
            fpm.forEach { yaml.appendLine("    - \"${it.escapeYamlString()}\"") }
        }
    }

    private fun appendSnapSection(
        yaml: StringBuilder,
        ctx: ElectronBuilderConfigContext,
    ) {
        val snap = ctx.dist.linux.snap
        yaml.appendLine("snap:")
        yaml.appendLine("  confinement: ${snap.confinement.id}")
        appendYamlIfNotNull(yaml, "  title", ctx.dist.appName?.takeIf { it.isNotBlank() })
        yaml.appendLine("  grade: ${snap.grade.id}")
        appendYamlIfNotNull(yaml, "  summary", snap.summary)
        appendYamlIfNotNull(yaml, "  compression", snap.compression?.id)
        if (snap.plugs.isNotEmpty()) {
            yaml.appendLine("  plugs:")
            snap.plugs.forEach { yaml.appendLine("    - \"${it.escapeYamlString()}\"") }
        }
        if (snap.stagePackages.isNotEmpty()) {
            yaml.appendLine("  stagePackages:")
            snap.stagePackages.forEach { yaml.appendLine("    - \"${it.escapeYamlString()}\"") }
        }
    }

    private fun appendFlatpakSection(
        yaml: StringBuilder,
        ctx: ElectronBuilderConfigContext,
    ) {
        val flatpak = ctx.dist.linux.flatpak
        yaml.appendLine("flatpak:")
        yaml.appendLine("  runtime: ${flatpak.runtime}")
        yaml.appendLine("  runtimeVersion: \"${flatpak.runtimeVersion}\"")
        yaml.appendLine("  sdk: ${flatpak.sdk}")
        yaml.appendLine("  branch: ${flatpak.branch}")
        flatpak.license?.let {
            appendYamlIfNotNull(yaml, "  license", FileUtils.resolvePath(ctx.baseDir, it).absolutePath)
        }
        if (flatpak.finishArgs.isNotEmpty()) {
            yaml.appendLine("  finishArgs:")
            flatpak.finishArgs.forEach { yaml.appendLine("    - \"${it.escapeYamlString()}\"") }
        }
    }
}
