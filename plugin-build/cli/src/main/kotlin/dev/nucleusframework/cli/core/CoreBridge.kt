package dev.nucleusframework.cli.core

import dev.nucleusframework.cli.config.ExactReachabilityMode
import dev.nucleusframework.cli.config.FlathubArch
import dev.nucleusframework.cli.config.GraalvmChannel
import dev.nucleusframework.cli.config.GraalvmDistribution
import dev.nucleusframework.cli.config.LaunchAgentConfig
import dev.nucleusframework.cli.config.NativeImageGarbageCollector
import dev.nucleusframework.cli.config.PolkitActionConfig
import dev.nucleusframework.cli.config.PolkitAllowance
import dev.nucleusframework.cli.config.TargetFormat
import dev.nucleusframework.core.CoreExec
import dev.nucleusframework.core.CoreExecResult
import dev.nucleusframework.desktop.application.dsl.ExactReachabilityMetadata
import dev.nucleusframework.desktop.application.dsl.LaunchAgentSpec
import dev.nucleusframework.desktop.application.dsl.PolkitActionDefinition
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import java.io.File
import dev.nucleusframework.desktop.application.dsl.FlathubArch as CoreFlathubArch
import dev.nucleusframework.desktop.application.dsl.GraalvmChannel as CoreGraalvmChannel
import dev.nucleusframework.desktop.application.dsl.GraalvmDistribution as CoreGraalvmDistribution
import dev.nucleusframework.desktop.application.dsl.NativeImageGarbageCollector as CoreNativeImageGc
import dev.nucleusframework.desktop.application.dsl.PolkitAuthorization as CorePolkitAuthorization
import dev.nucleusframework.desktop.application.dsl.TargetFormat as CoreTargetFormat

/** Bridges CLI configuration and runtime primitives to the shared `:core` types. */
@Suppress("TooManyFunctions")
internal object CoreBridge {
    fun toCoreOs(os: HostOs): OS =
        when (os) {
            HostOs.Linux -> OS.Linux
            HostOs.MacOS -> OS.MacOS
            HostOs.Windows -> OS.Windows
        }

    fun toCoreArch(arch: HostArch): Arch =
        when (arch) {
            HostArch.X64 -> Arch.X64
            HostArch.Arm64 -> Arch.Arm64
        }

    fun toCoreTargetFormat(format: TargetFormat): CoreTargetFormat =
        when (format) {
            TargetFormat.RawAppImage -> CoreTargetFormat.RawAppImage
            TargetFormat.Pkg -> CoreTargetFormat.Pkg
            TargetFormat.Deb -> CoreTargetFormat.Deb
            TargetFormat.Rpm -> CoreTargetFormat.Rpm
            TargetFormat.Dmg -> CoreTargetFormat.Dmg
            TargetFormat.Exe -> CoreTargetFormat.Exe
            TargetFormat.Msi -> CoreTargetFormat.Msi
            TargetFormat.Nsis -> CoreTargetFormat.Nsis
            TargetFormat.NsisWeb -> CoreTargetFormat.NsisWeb
            TargetFormat.Portable -> CoreTargetFormat.Portable
            TargetFormat.AppX -> CoreTargetFormat.AppX
            TargetFormat.AppImage -> CoreTargetFormat.AppImage
            TargetFormat.Pacman -> CoreTargetFormat.Pacman
            TargetFormat.Snap -> CoreTargetFormat.Snap
            TargetFormat.Flatpak -> CoreTargetFormat.Flatpak
            TargetFormat.Zip -> CoreTargetFormat.Zip
            TargetFormat.Tar -> CoreTargetFormat.Tar
            TargetFormat.SevenZ -> CoreTargetFormat.SevenZ
        }

    fun toCoreFlathubArch(arch: FlathubArch): CoreFlathubArch =
        when (arch) {
            FlathubArch.X86_64 -> CoreFlathubArch.X86_64
            FlathubArch.Aarch64 -> CoreFlathubArch.AARCH64
        }

    fun toCorePolkitAuth(auth: PolkitAllowance): CorePolkitAuthorization =
        when (auth) {
            PolkitAllowance.No -> CorePolkitAuthorization.No
            PolkitAllowance.Yes -> CorePolkitAuthorization.Yes
            PolkitAllowance.AuthSelf -> CorePolkitAuthorization.AuthSelf
            PolkitAllowance.AuthSelfKeep -> CorePolkitAuthorization.AuthSelfKeep
            PolkitAllowance.AuthAdmin -> CorePolkitAuthorization.AuthAdmin
            PolkitAllowance.AuthAdminKeep -> CorePolkitAuthorization.AuthAdminKeep
        }

    fun toCorePolkitAction(action: PolkitActionConfig): PolkitActionDefinition =
        PolkitActionDefinition(action.id).apply {
            message = action.message
            description = action.description
            allowActive = toCorePolkitAuth(action.allowActive)
            allowInactive = toCorePolkitAuth(action.allowInactive)
            allowAny = toCorePolkitAuth(action.allowAny)
        }

    fun toCoreLaunchAgentSpec(agent: LaunchAgentConfig): LaunchAgentSpec =
        LaunchAgentSpec(
            label = agent.label,
            programArguments = agent.programArguments,
            startInterval = agent.startInterval,
            runAtLoad = agent.runAtLoad,
            keepAlive = agent.keepAlive,
        )

    fun toCoreNativeImageGc(gc: NativeImageGarbageCollector?): CoreNativeImageGc? =
        when (gc) {
            null -> null
            NativeImageGarbageCollector.Serial -> CoreNativeImageGc.SERIAL
            NativeImageGarbageCollector.G1 -> CoreNativeImageGc.G1
            NativeImageGarbageCollector.Epsilon -> CoreNativeImageGc.EPSILON
        }

    fun toCoreExactReachability(
        mode: ExactReachabilityMode,
        packages: List<String>,
    ): ExactReachabilityMetadata =
        when (mode) {
            ExactReachabilityMode.Off -> ExactReachabilityMetadata.OFF
            ExactReachabilityMode.AppPackages -> ExactReachabilityMetadata.APP_PACKAGES
            ExactReachabilityMode.Packages -> ExactReachabilityMetadata.packages(packages)
        }

    fun toCoreGraalvmDistribution(distribution: GraalvmDistribution): CoreGraalvmDistribution =
        when (distribution) {
            GraalvmDistribution.Community -> CoreGraalvmDistribution.COMMUNITY
            GraalvmDistribution.Oracle -> CoreGraalvmDistribution.ORACLE
        }

    fun toCoreGraalvmChannel(channel: GraalvmChannel): CoreGraalvmChannel =
        when (channel) {
            GraalvmChannel.Innovation -> CoreGraalvmChannel.INNOVATION
            GraalvmChannel.Lts -> CoreGraalvmChannel.LTS
        }

    fun asCoreExec(runner: ProcessRunner): CoreExec =
        CoreExec { command, workingDir, environment ->
            val rawExe = command.first()
            val exeFile =
                if (!rawExe.contains('/') && !rawExe.contains('\\')) {
                    OsUtils.findInPath(rawExe) ?: File(rawExe)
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
