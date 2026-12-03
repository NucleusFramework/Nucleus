package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.NucleusLogger
import dev.nucleusframework.packaging.PackagingServices
import dev.nucleusframework.packaging.ProcessBuilderExecutor
import dev.nucleusframework.packaging.ProcessExecutor
import org.gradle.api.logging.Logger

/** Adapts Gradle's [Logger] to the build-system-agnostic [NucleusLogger] contract. */
internal class GradleLogger(
    private val delegate: Logger,
) : NucleusLogger {
    override fun debug(message: String) = delegate.debug(message)

    override fun info(message: String) = delegate.info(message)

    override fun lifecycle(message: String) = delegate.lifecycle(message)

    override fun warn(message: String) = delegate.warn(message)

    override fun error(message: String) = delegate.error(message)
}

internal object GradlePackagingServices {
    fun of(
        logger: Logger,
        processExecutor: ProcessExecutor = ProcessBuilderExecutor,
    ): PackagingServices =
        PackagingServices(
            logger = GradleLogger(logger),
            processExecutor = processExecutor,
        )
}

internal fun gradlePackagingServices(
    logger: Logger,
    processExecutor: ProcessExecutor = ProcessBuilderExecutor,
): PackagingServices = GradlePackagingServices.of(logger, processExecutor)
