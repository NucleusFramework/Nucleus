package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.internal.utils.OS
import java.io.File
import java.io.InputStream

/**
 * Accesses packaging resources bundled inside `nucleus-packaging` (default icons, macOS
 * entitlements, default ProGuard rules, sandbox shim JAR, electron-builder lockfile, AppX widgets
 * manifest, and GraalVM L1/L3 reachability metadata).
 */
internal object NucleusBundledResources {
    const val DEFAULT_ICON_LINUX: String = "default-compose-desktop-icon-linux.png"
    const val DEFAULT_ICON_MAC: String = "default-compose-desktop-icon-mac.icns"
    const val DEFAULT_ICON_WINDOWS: String = "default-compose-desktop-icon-windows.ico"
    const val DEFAULT_ENTITLEMENTS: String = "default-entitlements.plist"
    const val DEFAULT_SANDBOX_ENTITLEMENTS: String = "default-sandbox-entitlements.plist"
    const val DEFAULT_SANDBOX_RUNTIME_ENTITLEMENTS: String = "default-sandbox-runtime-entitlements.plist"
    const val DEFAULT_PROGUARD_RULES: String = "nucleus-default-compose-desktop-rules.pro"
    const val OBFUSCATION_SAFETY_RULES: String = "nucleus-obfuscation-safety-rules.pro"
    const val SANDBOX_SHIM_JAR: String = "nucleus/sandbox/nucleus-sandbox-shim.jar"
    const val ELECTRON_BUILDER_PACKAGE_JSON: String = "nucleus/electron-builder/package.json"
    const val ELECTRON_BUILDER_PACKAGE_LOCK: String = "nucleus/electron-builder/package-lock.json"
    const val GRAALVM_LIBRARY_INDEX: String = "nucleus/graalvm/library-metadata/index.txt"
    const val APPX_WIDGETS_MANIFEST: String = "nucleus/appx/AppxManifest-widgets.xml"

    /** Opens a bundled classpath resource or throws [IllegalStateException] if missing. */
    fun openStream(path: String): InputStream =
        NucleusBundledResources::class.java.classLoader.getResourceAsStream(path)
            ?: error("Missing bundled Nucleus packaging resource: '$path'")

    /** Reads a bundled UTF-8 text resource. */
    fun readText(path: String): String = openStream(path).bufferedReader(Charsets.UTF_8).use { it.readText() }

    /** Reads a bundled binary resource. */
    fun readBytes(path: String): ByteArray = openStream(path).use { it.readBytes() }

    /** Extracts a bundled resource to [targetFile], creating parent directories if needed. */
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
