package dev.nucleusframework.desktop.application.internal.electronbuilder

import dev.nucleusframework.desktop.application.internal.asCoreExec
import dev.nucleusframework.desktop.application.internal.asNucleusLogger
import org.gradle.api.logging.Logger
import org.gradle.process.ExecOperations

/** Gradle factory for `:nucleus-packaging`'s [ElectronBuilderToolManager] backed by [ExecOperations] and [Logger]. */
internal fun ElectronBuilderToolManager(
    execOperations: ExecOperations,
    logger: Logger,
): ElectronBuilderToolManager = ElectronBuilderToolManager(execOperations.asCoreExec(), logger.asNucleusLogger())
