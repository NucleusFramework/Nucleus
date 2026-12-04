package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.NodeJsSettings
import dev.nucleusframework.desktop.application.tasks.AbstractElectronBuilderPackageTask
import org.gradle.api.Project

/**
 * Copies the `nodejs { }` DSL onto a packaging task. The cache directory defaults to
 * `<gradle-user-home>/nucleus/nodejs`, next to the GraalVM and JDK toolchains.
 */
internal fun AbstractElectronBuilderPackageTask.configureNodeJs(
    project: Project,
    nodejs: NodeJsSettings,
) {
    nodeAutoDownload.set(nodejs.autoDownload)
    nodeVersion.set(nodejs.version)
    nodeInstallDir.set(
        nodejs.installDir
            .map { it.asFile.absolutePath }
            .orElse(project.gradle.gradleUserHomeDir.resolve("nucleus/nodejs").absolutePath),
    )
}
