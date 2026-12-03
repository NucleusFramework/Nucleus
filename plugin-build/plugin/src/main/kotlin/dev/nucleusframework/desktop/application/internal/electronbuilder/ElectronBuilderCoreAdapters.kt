package dev.nucleusframework.desktop.application.internal.electronbuilder

import dev.nucleusframework.desktop.application.internal.asCoreExec
import dev.nucleusframework.desktop.application.internal.asNucleusLogger
import org.gradle.api.logging.Logger
import org.gradle.process.ExecOperations
import java.io.File

/** Gradle factory for `:core`'s [ElectronBuilderToolManager] backed by [ExecOperations] and [Logger]. */
internal fun ElectronBuilderToolManager(
    execOperations: ExecOperations,
    logger: Logger,
): ElectronBuilderToolManager = ElectronBuilderToolManager(execOperations.asCoreExec(), logger.asNucleusLogger())

/** Gradle [Logger] overload delegating to `:core`'s [NodeJsDetector.detectNode]. */
internal fun NodeJsDetector.detectNode(
    customNodePath: String?,
    logger: Logger,
): File? = detectNode(customNodePath, logger.asNucleusLogger())

/** Gradle [Logger] overload delegating to `:core`'s [NodeJsDetector.detectNpm]. */
internal fun NodeJsDetector.detectNpm(
    customNodePath: String?,
    logger: Logger,
): File? = detectNpm(customNodePath, logger.asNucleusLogger())

/** Gradle [Logger] overload delegating to `:core`'s [NodeJsDetector.detectNpx]. */
internal fun NodeJsDetector.detectNpx(
    customNodePath: String?,
    logger: Logger,
): File? = detectNpx(customNodePath, logger.asNucleusLogger())
