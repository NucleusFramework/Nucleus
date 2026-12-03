@file:Suppress("TooManyFunctions")

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.LaunchAgentDefinition
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.packaging.NucleusLogger
import dev.nucleusframework.packaging.PackagingServices
import dev.nucleusframework.packaging.ProcessBuilderExecutor
import dev.nucleusframework.packaging.ProcessExecutor
import dev.nucleusframework.packaging.ProcessResult
import org.gradle.api.artifacts.component.ComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.logging.Logger
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import java.io.File

/** Adapts a Gradle [Logger] to the Gradle-free [NucleusLogger] interface used by `nucleus-packaging`. */
internal fun Logger.asNucleusLogger(): NucleusLogger =
    object : NucleusLogger {
        override fun debug(message: String) = this@asNucleusLogger.debug(message)

        override fun info(message: String) = this@asNucleusLogger.info(message)

        override fun lifecycle(message: String) = this@asNucleusLogger.lifecycle(message)

        override fun warn(message: String) = this@asNucleusLogger.warn(message)

        override fun error(message: String) = this@asNucleusLogger.error(message)
    }

/** Adapts Gradle [ExecOperations] to the Gradle-free [ProcessExecutor] interface used by `nucleus-packaging`. */
internal fun ExecOperations.asCoreExec(): ProcessExecutor =
    ProcessExecutor { command, workingDir, environment ->
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val result =
            exec { spec ->
                spec.commandLine(command)
                if (workingDir != null) spec.workingDir(workingDir)
                if (environment.isNotEmpty()) spec.environment(environment)
                spec.standardOutput = stdout
                spec.errorOutput = stderr
                spec.isIgnoreExitValue = true
            }
        val outStr = stdout.toString(Charsets.UTF_8.name())
        val errStr = stderr.toString(Charsets.UTF_8.name())
        val merged =
            buildString {
                if (outStr.isNotEmpty()) append(outStr)
                if (errStr.isNotEmpty()) {
                    if (isNotEmpty()) append('\n')
                    append(errStr)
                }
            }
        ProcessResult(result.exitValue, output = merged, stdout = outStr, stderr = errStr)
    }

/** Adapts a Gradle [Logger] (and optional [ProcessExecutor]) into [PackagingServices]. */
internal fun Logger.asPackagingServices(
    processExecutor: ProcessExecutor = ProcessBuilderExecutor,
): PackagingServices =
    PackagingServices(
        logger = asNucleusLogger(),
        processExecutor = processExecutor,
    )

/** Adapts [ExternalToolRunner] to the Gradle-free [ProcessExecutor] interface used by `nucleus-packaging`. */
internal fun ExternalToolRunner.asCoreExec(
    logToConsole: ExternalToolRunner.LogToConsole = ExternalToolRunner.LogToConsole.Never,
): ProcessExecutor =
    ProcessExecutor { command, workingDir, environment ->
        var capturedStdout = ""
        val result =
            this(
                tool = File(command.first()),
                args = command.drop(1),
                environment = environment,
                workingDir = workingDir,
                checkExitCodeIsNormal = false,
                processStdout = { capturedStdout = it },
                logToConsole = logToConsole,
            )
        ProcessResult(result.exitValue, output = capturedStdout, stdout = capturedStdout, stderr = "")
    }

/** Gradle factory for `:core`'s [LinuxSigner] backed by [ExternalToolRunner] and Gradle [Logger]. */
internal fun LinuxSigner(
    runTool: ExternalToolRunner,
    logger: Logger,
): LinuxSigner = LinuxSigner(runTool.asCoreExec(), logger.asNucleusLogger())

/** Gradle [Logger] overload delegating to `:core`'s [updateExecutableTypeInAppImage]. */
internal fun updateExecutableTypeInAppImage(
    appImageDir: File,
    targetFormat: TargetFormat,
    logger: Logger,
    appVersion: String? = null,
) = updateExecutableTypeInAppImage(appImageDir, targetFormat, logger.asNucleusLogger(), appVersion)

/** Gradle [Logger] overload delegating to `:core`'s [stripMachOFileSafely]. */
internal fun stripMachOFileSafely(
    binary: File,
    logger: Logger,
    commandRunner: MachOCommandRunner = defaultMachOCommandRunner,
): Boolean = stripMachOFileSafely(binary, logger.asNucleusLogger(), commandRunner)

/** Gradle [Logger] overload delegating to `:core`'s [mutateMachOFileSafely]. */
@Suppress("LongParameterList")
internal fun mutateMachOFileSafely(
    binary: File,
    operation: String,
    logger: Logger,
    commandRunner: MachOCommandRunner = defaultMachOCommandRunner,
    mutate: (copy: File, commandRunner: MachOCommandRunner) -> MachOCommandResult,
    validateExtra: ((copy: File, commandRunner: MachOCommandRunner) -> String?)? = null,
): Boolean = mutateMachOFileSafely(binary, operation, logger.asNucleusLogger(), commandRunner, mutate, validateExtra)

/** Gradle [Logger] overload delegating to `:core`'s [patchMachOBuildVersion]. */
internal fun patchMachOBuildVersion(
    binary: File,
    minVersion: String,
    sdkVersion: String,
    logger: Logger,
): Boolean = patchMachOBuildVersion(binary, minVersion, sdkVersion, logger.asNucleusLogger())

/** Gradle [Logger] overload delegating to `:core`'s [padDmgBackgroundForTitleBar]. */
internal fun padDmgBackgroundForTitleBar(
    source: File,
    outputDir: File,
    logger: Logger,
): File = padDmgBackgroundForTitleBar(source, outputDir, logger.asNucleusLogger())

/** Gradle [Logger] overload delegating to `:core`'s [MsvcRedistLocator.bundleIntoAppImage]. */
internal fun MsvcRedistLocator.bundleIntoAppImage(
    destinationDir: File,
    dlls: List<String>,
    logger: Logger,
    crtDir: File? = if (dlls.isEmpty()) null else locateCrtDir(currentArch.id),
) = bundleIntoAppImage(destinationDir, dlls, logger.asNucleusLogger(), crtDir)

/** Gradle DSL overload delegating to `:core`'s [LaunchAgentPlistGenerator.generate]. */
internal fun LaunchAgentPlistGenerator.generate(
    agent: LaunchAgentDefinition,
    destDir: File,
    packageName: String,
) = generate(agent.toSpec(), destDir, packageName)

/**
 * `group:module` of a resolved module, or the project path (`:shared`) of a project dependency;
 * `null` for anything else (a file dependency).
 */
internal fun ConsumerProguardRules.coordinateOf(id: ComponentIdentifier): String? =
    when (id) {
        is ModuleComponentIdentifier -> "${id.group}:${id.module}"
        is ProjectComponentIdentifier -> id.projectPath
        else -> null
    }
