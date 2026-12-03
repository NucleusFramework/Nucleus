package dev.nucleusframework.desktop.application.internal.electronbuilder

import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.internal.utils.Arch

internal fun appendLinuxSection(
    yaml: StringBuilder,
    linux: EbLinuxSpec,
    targetFormat: TargetFormat,
    targetArch: Arch,
) {
    yaml.appendLine("linux:")
    yaml.appendLine("  target:")
    yaml.appendLine("    - target: ${targetFormat.electronBuilderTarget}")
    yaml.appendLine("      arch: ${targetArch.id}")
    appendYamlIfNotNull(yaml, "  executableName", linux.executableName)
    appendYamlIfNotNull(yaml, "  icon", linux.iconPath)
    appendYamlIfNotNull(yaml, "  category", linux.category)
    appendYamlIfNotNull(yaml, "  maintainer", linux.maintainer)
    appendYamlIfNotNull(yaml, "  vendor", linux.vendor)
    appendYamlIfNotNull(yaml, "  description", linux.description)
    appendYamlIfNotNull(yaml, "  synopsis", linux.synopsis)
    if (linux.desktopEntries.isNotEmpty()) {
        yaml.appendLine("  desktop:")
        yaml.appendLine("    entry:")
        for ((key, value) in linux.desktopEntries) {
            yaml.appendLine("      \"${key.escapeForYamlDoubleQuotes()}\": \"${value.escapeForYamlDoubleQuotes()}\"")
        }
    }

    when (targetFormat) {
        TargetFormat.Deb -> appendLinuxFpmSection(yaml, "deb", linux.debDepends, linux.debRecommends, linux)
        TargetFormat.Rpm -> appendLinuxFpmSection(yaml, "rpm", linux.rpmDepends, emptyList(), linux)
        TargetFormat.Pacman -> appendLinuxFpmSection(yaml, "pacman", linux.pacmanDepends, emptyList(), linux)
        TargetFormat.Snap -> appendSnapSection(yaml, linux.snap)
        TargetFormat.Flatpak -> appendFlatpakSection(yaml, linux.flatpak)
        else -> Unit
    }
}

private fun appendLinuxFpmSection(
    yaml: StringBuilder,
    section: String,
    depends: List<String>,
    recommends: List<String>,
    linux: EbLinuxSpec,
) {
    yaml.appendLine("$section:")
    if (depends.isNotEmpty()) {
        yaml.appendLine("  depends:")
        for (dep in depends) {
            yaml.appendLine("    - \"$dep\"")
        }
    }
    if (recommends.isNotEmpty()) {
        yaml.appendLine("  recommends:")
        for (rec in recommends) {
            yaml.appendLine("    - \"$rec\"")
        }
    }
    appendYamlIfNotNull(yaml, "  afterInstall", linux.afterInstallPath)
    appendYamlIfNotNull(yaml, "  afterRemove", linux.afterRemovePath)
    if (linux.fpmArgs.isNotEmpty()) {
        yaml.appendLine("  fpm:")
        for (arg in linux.fpmArgs) {
            yaml.appendLine("    - \"${arg.escapeForYamlDoubleQuotes()}\"")
        }
    }
}

private fun appendSnapSection(
    yaml: StringBuilder,
    snap: EbSnapSpec,
) {
    yaml.appendLine("snap:")
    yaml.appendLine("  confinement: ${snap.confinementId}")
    appendYamlIfNotNull(yaml, "  title", snap.title)
    yaml.appendLine("  grade: ${snap.gradeId}")
    appendYamlIfNotNull(yaml, "  summary", snap.summary)
    appendYamlIfNotNull(yaml, "  base", snap.base)
    if (snap.autoStart) {
        yaml.appendLine("  autoStart: true")
    }
    appendYamlIfNotNull(yaml, "  compression", snap.compressionId)
    if (snap.plugs.isNotEmpty()) {
        yaml.appendLine("  plugs:")
        for (plug in snap.plugs) {
            yaml.appendLine("    - \"$plug\"")
        }
    }
    if (snap.stagePackages.isNotEmpty()) {
        yaml.appendLine("  stagePackages:")
        for (pkg in snap.stagePackages) {
            yaml.appendLine("    - \"$pkg\"")
        }
    }
}

private fun appendFlatpakSection(
    yaml: StringBuilder,
    flatpak: EbFlatpakSpec,
) {
    yaml.appendLine("flatpak:")
    yaml.appendLine("  runtime: ${flatpak.runtime}")
    yaml.appendLine("  runtimeVersion: \"${flatpak.runtimeVersion}\"")
    yaml.appendLine("  sdk: ${flatpak.sdk}")
    yaml.appendLine("  branch: ${flatpak.branch}")
    appendYamlIfNotNull(yaml, "  license", flatpak.licensePath)
    if (flatpak.finishArgs.isNotEmpty()) {
        yaml.appendLine("  finishArgs:")
        for (arg in flatpak.finishArgs) {
            yaml.appendLine("    - \"$arg\"")
        }
    }
}

internal fun appendYamlIfNotNull(
    yaml: StringBuilder,
    key: String,
    value: String?,
) {
    if (value != null) {
        yaml.appendLine("$key: \"${value.escapeForYamlDoubleQuotes()}\"")
    }
}

internal fun String.escapeForYamlDoubleQuotes(): String =
    replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t")
