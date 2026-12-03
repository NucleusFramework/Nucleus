package dev.nucleusframework.cli.core

import dev.nucleusframework.cli.config.LaunchAgentConfig
import dev.nucleusframework.cli.config.PolkitActionConfig
import dev.nucleusframework.core.CoreExec
import dev.nucleusframework.core.CoreExecResult
import dev.nucleusframework.desktop.application.dsl.LaunchAgentSpec
import dev.nucleusframework.desktop.application.dsl.PolkitActionDefinition
import dev.nucleusframework.internal.utils.findExecutableInPath
import java.io.File

/** Bridges CLI configuration and runtime primitives to the shared `:core` types. */
internal object CoreBridge {
    fun toCorePolkitAction(action: PolkitActionConfig): PolkitActionDefinition =
        PolkitActionDefinition(action.id).apply {
            message = action.message
            description = action.description
            allowActive = action.allowActive
            allowInactive = action.allowInactive
            allowAny = action.allowAny
        }

    fun toCoreLaunchAgentSpec(agent: LaunchAgentConfig): LaunchAgentSpec =
        LaunchAgentSpec(
            label = agent.label,
            programArguments = agent.programArguments,
            startInterval = agent.startInterval,
            runAtLoad = agent.runAtLoad,
            keepAlive = agent.keepAlive,
        )

    fun asCoreExec(runner: ProcessRunner): CoreExec =
        CoreExec { command, workingDir, environment ->
            val rawExe = command.first()
            val exeFile =
                if (!rawExe.contains('/') && !rawExe.contains('\\')) {
                    findExecutableInPath(rawExe) ?: File(rawExe)
                } else {
                    File(rawExe)
                }
            val result =
                runner.run(
                    ProcessSpec(
                        executable = exeFile,
                        args = command.drop(1),
                        workingDir = workingDir,
                        environment = environment,
                        checkExitCode = false,
                        logMode = LogMode.OnlyWhenVerbose,
                    ),
                )
            val merged =
                buildString {
                    if (result.stdout.isNotEmpty()) append(result.stdout)
                    if (result.stderr.isNotEmpty()) {
                        if (isNotEmpty()) append('\n')
                        append(result.stderr)
                    }
                }
            CoreExecResult(
                exitCode = result.exitCode,
                output = merged,
                stdout = result.stdout,
                stderr = result.stderr,
            )
        }
}
