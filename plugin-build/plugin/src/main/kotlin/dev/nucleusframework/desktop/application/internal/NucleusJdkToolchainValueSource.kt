package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.process.ExecOperations
import java.io.File
import javax.inject.Inject

/**
 * Configuration-cache-safe entry point to [NucleusJdkToolchainProvisioner].
 * Stays lazy so `gradlew tasks` / an IDE sync never downloads the JDK.
 */
internal abstract class NucleusJdkToolchainValueSource :
    ValueSource<String, NucleusJdkToolchainValueSource.Params> {
    interface Params : ValueSourceParameters {
        val installBaseDir: Property<String>
    }

    @get:Inject
    abstract val execOperations: ExecOperations

    override fun obtain(): String {
        val request =
            NucleusJdkToolchainRequest(
                os = currentOS,
                arch = currentArch,
                installBaseDir = File(parameters.installBaseDir.get()),
            )
        return NucleusJdkToolchainProvisioner
            .provision(
                request,
                execOperations.asCoreExec(),
                Logging.getLogger(NucleusJdkToolchainProvisioner::class.java).asNucleusLogger(),
            ).absolutePath
    }
}
