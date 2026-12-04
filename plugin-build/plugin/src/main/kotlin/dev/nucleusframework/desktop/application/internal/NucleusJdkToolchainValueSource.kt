package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.JdkResolveRequest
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
 * Configuration-cache-safe entry point to [NucleusToolchains.resolveJdk].
 * Stays lazy so `gradlew tasks` / an IDE sync never downloads the JDK.
 */
internal abstract class NucleusJdkToolchainValueSource :
    ValueSource<String, NucleusJdkToolchainValueSource.Params> {
    interface Params : ValueSourceParameters {
        val installBaseDir: Property<String>
    }

    @get:Inject
    abstract val execOperations: ExecOperations

    override fun obtain(): String =
        NucleusToolchains
            .resolveJdk(
                request =
                    JdkResolveRequest(
                        autoDownloadLatest = true,
                        installBaseDir = File(parameters.installBaseDir.get()),
                    ),
                services =
                    PackagingServices(
                        logger = Logging.getLogger(NucleusJdkToolchainValueSource::class.java).asNucleusLogger(),
                        processExecutor = execOperations.asCoreExec(),
                    ),
            ).absolutePath
}
