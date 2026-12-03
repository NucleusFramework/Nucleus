package dev.nucleusframework.cli.core

import dev.nucleusframework.internal.utils.OS
import java.io.File
import java.io.InputStream

/**
 * Unpacks resources embedded inside the CLI JAR (shared directly with `plugin-build/plugin`):
 * default icons, macOS entitlements, ProGuard rules, sandbox shim JAR, electron-builder lockfile,
 * and GraalVM L1/L3 reachability metadata.
 */
internal object EmbeddedResources {
    const val DEFAULT_ICON_LINUX = "default-compose-desktop-icon-linux.png"
    const val DEFAULT_ICON_MAC = "default-compose-desktop-icon-mac.icns"
    const val DEFAULT_ICON_WINDOWS = "default-compose-desktop-icon-windows.ico"
    const val DEFAULT_ENTITLEMENTS = "default-entitlements.plist"
    const val DEFAULT_SANDBOX_ENTITLEMENTS = "default-sandbox-entitlements.plist"
    const val DEFAULT_SANDBOX_RUNTIME_ENTITLEMENTS = "default-sandbox-runtime-entitlements.plist"
    const val DEFAULT_PROGUARD_RULES = "nucleus-default-compose-desktop-rules.pro"
    const val OBFUSCATION_SAFETY_RULES = "nucleus-obfuscation-safety-rules.pro"
    const val SANDBOX_SHIM_JAR = "nucleus/sandbox/nucleus-sandbox-shim.jar"
    const val ELECTRON_BUILDER_PACKAGE_JSON = "nucleus/electron-builder/package.json"
    const val ELECTRON_BUILDER_PACKAGE_LOCK = "nucleus/electron-builder/package-lock.json"
    const val GRAALVM_LIBRARY_INDEX = "nucleus/graalvm/library-metadata/index.txt"
    const val APPX_WIDGETS_MANIFEST = "nucleus/appx/AppxManifest-widgets.xml"

    /** Opens an embedded classpath resource or throws [NucleusCliException] if missing. */
    fun openStream(path: String): InputStream =
        EmbeddedResources::class.java.classLoader.getResourceAsStream(path)
            ?: throw NucleusCliException("Missing embedded Nucleus resource: '$path'")

    /** Reads an embedded UTF-8 text resource. */
    fun readText(path: String): String = openStream(path).bufferedReader(Charsets.UTF_8).use { it.readText() }

    /** Reads an embedded binary resource. */
    fun readBytes(path: String): ByteArray = openStream(path).use { it.readBytes() }

    /** Extracts an embedded resource to [targetFile], creating parent directories if needed. */
    fun extractTo(
        resourcePath: String,
        targetFile: File,
    ): File {
        targetFile.parentFile?.mkdirs()
        openStream(resourcePath).use { input ->
            targetFile.outputStream().buffered().use { output ->
                input.copyTo(output)
            }
        }
        return targetFile
    }

    /** Returns the default icon resource path for [os]. */
    fun defaultIconFor(os: OS): String =
        when (os) {
            OS.Linux -> DEFAULT_ICON_LINUX
            OS.MacOS -> DEFAULT_ICON_MAC
            OS.Windows -> DEFAULT_ICON_WINDOWS
        }

    /** Returns the L3 platform GraalVM metadata resource path for [os]. */
    fun platformGraalvmMetadataFor(os: OS): String =
        when (os) {
            OS.Linux -> "nucleus/graalvm/platform-metadata/linux-reachability-metadata.json"
            OS.MacOS -> "nucleus/graalvm/platform-metadata/macos-reachability-metadata.json"
            OS.Windows -> "nucleus/graalvm/platform-metadata/windows-reachability-metadata.json"
        }
}
