package dev.nucleusframework.desktop.application.internal

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Properties
import java.util.UUID
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/** Deterministic COM CLSID for Windows 11 widgets derived from the package [identity]. */
public fun windowsWidgetsClsid(identity: String): UUID =
    UUID.nameUUIDFromBytes("nucleus-windows-widgets:$identity".toByteArray())

/** Structured inputs for generating `nucleus/nucleus-app.properties`. */
public data class NucleusAppPropertiesSpec(
    public val appId: String,
    public val appVersion: String? = null,
    public val appVendor: String? = null,
    public val appDescription: String? = null,
    public val appName: String? = null,
    public val appAumid: String? = null,
    public val startupWmClass: String? = null,
    public val linuxDesktopEntryId: String? = null,
    public val startupTaskId: String? = null,
    public val windowsWidgetsClsid: String? = null,
    public val idleGc: Boolean = false,
    public val partialRedraw: Boolean = false,
    public val mallocArenas: Boolean = false,
)

/**
 * Shared generator for `nucleus/nucleus-app.properties` (ISO-8859-1 `Properties.store(OutputStream)`
 * encoding so non-Latin1 characters escape as `\uXXXX` and round-trip through `Properties.load`)
 * and optional metadata JAR packaging for standalone CLI builds.
 */
public object NucleusAppPropertiesWriter {
    public const val RESOURCE_ENTRY: String = "nucleus/nucleus-app.properties"
    public const val METADATA_JAR_NAME: String = "nucleus-app-metadata.jar"

    /** Renders the encoded `.properties` bytes for [spec]. */
    public fun toPropertiesBytes(spec: NucleusAppPropertiesSpec): ByteArray {
        val props = Properties()
        props["app.id"] = spec.appId
        spec.appVersion?.let { props["app.version"] = it }
        spec.appVendor?.let { props["app.vendor"] = it }
        spec.appDescription?.let { props["app.description"] = it }
        spec.appName?.let { props["app.name"] = it }
        props["app.aumid"] = spec.appAumid ?: spec.appId
        spec.startupWmClass?.let { props["startup.wm.class"] = it }
        spec.linuxDesktopEntryId?.let { props["linux.desktop.entry.id"] = it }
        spec.startupTaskId?.let { props["startup.task.id"] = it }
        spec.windowsWidgetsClsid?.let { props["windows.widgets.clsid"] = it }
        if (spec.idleGc) props[NUCLEUS_IDLE_GC_RESOURCE_KEY] = "true"
        if (spec.partialRedraw) props[NUCLEUS_PARTIAL_REDRAW_RESOURCE_KEY] = "true"
        if (spec.mallocArenas) props[NUCLEUS_MALLOC_ARENA_MAX_RESOURCE_KEY] = OPTIMIZED_MALLOC_ARENA_MAX.toString()

        return ByteArrayOutputStream().use { out ->
            props.store(out, null)
            out.toByteArray()
        }
    }

    /** Writes `nucleus/nucleus-app.properties` into [outputDir] and returns the written file. */
    public fun writeToDir(
        spec: NucleusAppPropertiesSpec,
        outputDir: File,
    ): File {
        val bytes = toPropertiesBytes(spec)
        val propFile = outputDir.resolve(RESOURCE_ENTRY)
        propFile.parentFile?.mkdirs()
        propFile.writeBytes(bytes)
        return propFile
    }

    /** Writes both `nucleus/nucleus-app.properties` and `nucleus-app-metadata.jar` into [outputDir]. */
    public fun writeToDirAndJar(
        spec: NucleusAppPropertiesSpec,
        outputDir: File,
    ): File {
        val bytes = toPropertiesBytes(spec)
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
