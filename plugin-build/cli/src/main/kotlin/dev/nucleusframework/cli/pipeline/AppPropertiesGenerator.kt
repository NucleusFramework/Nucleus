package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.NucleusConfig
import dev.nucleusframework.desktop.application.internal.NucleusAppPropertiesSpec
import dev.nucleusframework.desktop.application.internal.NucleusAppPropertiesWriter
import java.io.File

/**
 * Generates `nucleus/nucleus-app.properties` via `:core`'s [NucleusAppPropertiesWriter] and
 * packages it into `nucleus-app-metadata.jar` so any external build system gets `NucleusApp`
 * metadata automatically on the runtime classpath.
 */
internal object AppPropertiesGenerator {
    /** Generates both the loose properties file under [outputDir] and the metadata JAR. */
    fun generate(
        config: NucleusConfig,
        inputs: ResolvedInputs,
        outputDir: File,
    ): File {
        val dist = config.application.nativeDistributions
        val appId = AppIdentityResolver.resolveAppId(dist, inputs.packageName)
        val wmClass =
            dist.linux.startupWMClass?.takeIf { it.isNotBlank() }
                ?: inputs.mainClass.takeIf { it.isNotBlank() }?.replace('.', '-')
                ?: inputs.packageName
        val spec =
            NucleusAppPropertiesSpec(
                appId = appId,
                appVersion = inputs.packageVersion,
                appVendor = dist.vendor?.takeIf { it.isNotBlank() },
                appDescription = dist.description?.takeIf { it.isNotBlank() },
                appName = inputs.appName,
                appAumid = dist.windows.appx.applicationId ?: appId,
                startupWmClass = wmClass,
                linuxDesktopEntryId = dist.linux.desktopEntryName ?: inputs.packageName,
                windowsWidgetsClsid =
                    if (dist.windows.widgets.enabled && !dist.windows.widgets.clsid.isNullOrBlank()) {
                        dist.windows.widgets.clsid
                    } else {
                        null
                    },
                idleGc = inputs.optimizations.idleGc,
                partialRedraw = inputs.optimizations.partialRedraw,
                mallocArenas = inputs.optimizations.mallocArenas,
            )
        return NucleusAppPropertiesWriter.writeToDirAndJar(spec, outputDir)
    }
}
