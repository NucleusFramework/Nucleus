@file:Suppress("TooManyFunctions")

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.AbstractDistributions
import dev.nucleusframework.desktop.application.dsl.AbstractMacOSPlatformSettings
import dev.nucleusframework.desktop.application.dsl.MacAppExtension
import dev.nucleusframework.desktop.application.dsl.MacWidgetsSettings
import dev.nucleusframework.packaging.MacAppExtensionConfig
import dev.nucleusframework.packaging.MacWidgetsConfig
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

/** Resolves the macOS `.app` bundle directory name from Gradle DSL [distributions] and [macOS]. */
internal fun resolveMacBundleName(
    distributions: AbstractDistributions,
    macOS: AbstractMacOSPlatformSettings,
    fallback: String,
): String =
    resolveMacBundleName(
        bundleName = macOS.bundleName,
        appName = distributions.appName,
        packageName = macOS.packageName ?: distributions.packageName,
        fallback = fallback,
    )

/** Converts DSL [MacWidgetsSettings] into [MacWidgetsConfig]. */
internal fun MacWidgetsSettings.toConfig(): MacWidgetsConfig =
    MacWidgetsConfig(
        enabled = definitions.isNotEmpty(),
        appGroupId = appGroup,
        definitions =
            definitions.map { w ->
                dev.nucleusframework.packaging.MacWidgetDefinitionConfig(
                    kind = w.kind,
                    displayName = w.displayName,
                    description = w.description,
                    families = w.families.map { it.rawValue },
                )
            },
    )

/** Converts DSL [MacAppExtension] into [MacAppExtensionConfig] when `.appex` is configured. */
internal fun MacAppExtension.toConfigOrNull(): MacAppExtensionConfig? =
    appex?.let { file ->
        MacAppExtensionConfig(
            path = file.absolutePath,
            entitlementsFile = entitlements?.absolutePath,
            provisioningProfile = provisioningProfile?.absolutePath,
            name = name,
        )
    }

/**
 * `group:module` of a resolved module, or the project path (`:shared`) of a project dependency;
 * `null` for anything else (a file dependency).
 */
internal fun coordinateOf(id: ComponentIdentifier): String? =
    when (id) {
        is ModuleComponentIdentifier -> "${id.group}:${id.module}"
        is ProjectComponentIdentifier -> id.projectPath
        else -> null
    }
