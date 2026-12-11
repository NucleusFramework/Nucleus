package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.GraalvmDistribution
import dev.nucleusframework.packaging.GraalvmResolveRequest
import dev.nucleusframework.packaging.GraalvmToolchainConfig
import dev.nucleusframework.packaging.NucleusToolchains
import dev.nucleusframework.packaging.PackagingServices
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.process.ExecOperations
import java.io.File
import javax.inject.Inject

/**
 * Configuration-cache-safe entry point to [NucleusToolchains.resolveGraalvm]. Provisioning runs
 * at configuration time (the resolved home feeds `Exec.executable` and `Copy.from`), and a
 * [ValueSource] with injected [ExecOperations] is Gradle's sanctioned way to start external
 * processes (`tar`) there. The value is also re-checked on configuration-cache hits, so a
 * deleted toolchain directory invalidates the entry and re-provisions.
 */
internal abstract class GraalvmToolchainValueSource :
    ValueSource<String, GraalvmToolchainValueSource.Params> {
    interface Params : ValueSourceParameters {
        val distribution: Property<GraalvmDistribution>
        val version: Property<String>
        val macosIntelFallback: Property<Boolean>
        val installBaseDir: Property<String>
    }

    @get:Inject
    abstract val execOperations: ExecOperations

    override fun obtain(): String =
        NucleusToolchains
            .resolveGraalvm(
                request =
                    GraalvmResolveRequest(
                        config =
                            GraalvmToolchainConfig(
                                distribution = parameters.distribution.get(),
                                version = parameters.version.get(),
                                autoDownload = true,
                            ),
                        installBaseDir = File(parameters.installBaseDir.get()),
                        macosIntelFallback = parameters.macosIntelFallback.get(),
                    ),
                services =
                    PackagingServices(
                        logger = Logging.getLogger(GraalvmToolchainValueSource::class.java).asNucleusLogger(),
                        processExecutor = execOperations.asCoreExec(),
                    ),
            ).home
            .absolutePath
}
