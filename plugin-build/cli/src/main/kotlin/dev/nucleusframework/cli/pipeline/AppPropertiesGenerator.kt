package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.NucleusConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Properties
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/**
 * Generates `nucleus/nucleus-app.properties` (matching `AbstractGenerateAppPropertiesTask` key
 * for key and using ISO-8859-1 `Properties.store(OutputStream)` encoding) and packages it into a
 * tiny `nucleus-app-metadata.jar` so any external build system gets `NucleusApp` metadata
 * automatically on the runtime classpath.
 */
internal object AppPropertiesGenerator {
    const val RESOURCE_ENTRY = "nucleus/nucleus-app.properties"
    const val METADATA_JAR_NAME = "nucleus-app-metadata.jar"

    /** Generates both the loose properties file under [outputDir] and [METADATA_JAR_NAME]. */
    fun generate(
        config: NucleusConfig,
        inputs: ResolvedInputs,
        outputDir: File,
    ): File {
        val dist = config.application.nativeDistributions
        val props = Properties()

        val appId =
            dist.macOS.bundleID
                ?: dist.linux.flathub.appId
                ?: dist.linux.flatpak.appId
                ?: dist.windows.appx.identityName
                ?: inputs.packageName
        props["app.id"] = appId
        props["app.version"] = inputs.packageVersion
        dist.vendor?.takeIf { it.isNotBlank() }?.let { props["app.vendor"] = it }
        dist.description?.takeIf { it.isNotBlank() }?.let { props["app.description"] = it }
        props["app.name"] = inputs.appName

        val aumid = dist.windows.appx.applicationId ?: appId
        props["app.aumid"] = aumid

        val wmClass =
            dist.linux.startupWMClass?.takeIf { it.isNotBlank() }
                ?: inputs.mainClass.takeIf { it.isNotBlank() }?.replace('.', '-')
                ?: inputs.packageName
        props["startup.wm.class"] = wmClass
        props["linux.desktop.entry.id"] = dist.linux.desktopEntryName ?: inputs.packageName

        if (dist.windows.widgets.enabled && !dist.windows.widgets.clsid.isNullOrBlank()) {
            props["windows.widgets.clsid"] = dist.windows.widgets.clsid
        }
        if (inputs.optimizations.idleGc) {
            props["optimization.idleGc"] = "true"
        }
        if (inputs.optimizations.partialRedraw) {
            props["optimization.partialRedraw"] = "true"
        }
        if (inputs.optimizations.mallocArenas) {
            props["optimization.mallocArenaMax"] = "2"
        }

        val bytes =
            ByteArrayOutputStream().use { out ->
                props.store(out, null)
                out.toByteArray()
            }

        val propFile = outputDir.resolve(RESOURCE_ENTRY)
        propFile.parentFile?.mkdirs()
        propFile.writeBytes(bytes)

        val jarFile = outputDir.resolve(METADATA_JAR_NAME)
        JarOutputStream(jarFile.outputStream().buffered()).use { jos ->
            val entry = JarEntry(RESOURCE_ENTRY).apply { time = 0L }
            jos.putNextEntry(entry)
            jos.write(bytes)
            jos.closeEntry()
        }
        return jarFile
    }
}
