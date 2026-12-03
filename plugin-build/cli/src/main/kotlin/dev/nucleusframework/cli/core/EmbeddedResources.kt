package dev.nucleusframework.cli.core

import dev.nucleusframework.desktop.application.internal.NucleusBundledResources
import dev.nucleusframework.internal.utils.OS
import java.io.File
import java.io.InputStream

/**
 * Thin CLI wrapper over `nucleus-packaging`'s [NucleusBundledResources], converting missing
 * resource errors into [NucleusCliException].
 */
internal object EmbeddedResources {
    const val DEFAULT_ICON_LINUX = NucleusBundledResources.DEFAULT_ICON_LINUX
    const val DEFAULT_ICON_MAC = NucleusBundledResources.DEFAULT_ICON_MAC
    const val DEFAULT_ICON_WINDOWS = NucleusBundledResources.DEFAULT_ICON_WINDOWS
    const val DEFAULT_ENTITLEMENTS = NucleusBundledResources.DEFAULT_ENTITLEMENTS
    const val DEFAULT_SANDBOX_ENTITLEMENTS = NucleusBundledResources.DEFAULT_SANDBOX_ENTITLEMENTS
    const val DEFAULT_SANDBOX_RUNTIME_ENTITLEMENTS = NucleusBundledResources.DEFAULT_SANDBOX_RUNTIME_ENTITLEMENTS
    const val DEFAULT_PROGUARD_RULES = NucleusBundledResources.DEFAULT_PROGUARD_RULES
    const val OBFUSCATION_SAFETY_RULES = NucleusBundledResources.OBFUSCATION_SAFETY_RULES
    const val SANDBOX_SHIM_JAR = NucleusBundledResources.SANDBOX_SHIM_JAR
    const val ELECTRON_BUILDER_PACKAGE_JSON = NucleusBundledResources.ELECTRON_BUILDER_PACKAGE_JSON
    const val ELECTRON_BUILDER_PACKAGE_LOCK = NucleusBundledResources.ELECTRON_BUILDER_PACKAGE_LOCK
    const val GRAALVM_LIBRARY_INDEX = NucleusBundledResources.GRAALVM_LIBRARY_INDEX
    const val APPX_WIDGETS_MANIFEST = NucleusBundledResources.APPX_WIDGETS_MANIFEST

    /** Opens an embedded classpath resource or throws [NucleusCliException] if missing. */
    fun openStream(path: String): InputStream =
        runCatching { NucleusBundledResources.openStream(path) }
            .getOrElse { throw NucleusCliException("Missing embedded Nucleus resource: '$path'") }

    /** Reads an embedded UTF-8 text resource. */
    fun readText(path: String): String = openStream(path).bufferedReader(Charsets.UTF_8).use { it.readText() }

    /** Reads an embedded binary resource. */
    fun readBytes(path: String): ByteArray = openStream(path).use { it.readBytes() }

    /** Extracts an embedded resource to [targetFile], creating parent directories if needed. */
    fun extractTo(
        resourcePath: String,
        targetFile: File,
    ): File =
        runCatching { NucleusBundledResources.extractTo(resourcePath, targetFile) }
            .getOrElse { throw NucleusCliException("Missing embedded Nucleus resource: '$resourcePath'") }

    /** Returns the default icon resource path for [os]. */
    fun defaultIconFor(os: OS): String = NucleusBundledResources.defaultIconFor(os)

    /** Returns the L3 platform GraalVM metadata resource path for [os]. */
    fun platformGraalvmMetadataFor(os: OS): String = NucleusBundledResources.platformGraalvmMetadataFor(os)
}
