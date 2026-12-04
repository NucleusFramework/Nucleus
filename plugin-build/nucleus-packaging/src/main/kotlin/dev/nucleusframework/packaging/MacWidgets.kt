package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.internal.MacWidgetsPackaging
import java.io.File

/**
 * Inputs for [NucleusPackaging.prepareMacWidgetsExtension], assembling the prebuilt macOS WidgetKit
 * extension (`NucleusWidgets.appex`) and its sandbox entitlements from `macOS.widgets`.
 */
@ExperimentalNucleusPackagingApi
public data class MacWidgetsRequest(
    /** Host application bundle identifier (`CFBundleIdentifier`). */
    val appBundleId: String,
    /** Application version string stamped into the extension's `Info.plist`. */
    val appVersion: String,
    /** Target CPU architecture of the packaged macOS app (`Arm64` -> `aarch64`, `X64` -> `x64`). */
    val arch: TargetArch,
    /** Runtime classpath JARs searched for the prebuilt `nucleus.widget-macos` native extension. */
    val runtimeJars: List<File>,
    /** Output directory receiving `NucleusWidgets.appex` and `NucleusWidgets.entitlements`. */
    val outputDir: File,
    /** Optional host app entitlements file checked for a matching App Group entry. */
    val appEntitlementsFile: File? = null,
)

/** Result of [NucleusPackaging.prepareMacWidgetsExtension]. */
@ExperimentalNucleusPackagingApi
public data class MacWidgetsResult(
    /** Generated `NucleusWidgets.appex` bundle directory. */
    val appexDir: File,
    /** Generated `NucleusWidgets.entitlements` file for the widget extension. */
    val entitlementsFile: File,
    /** Ready-to-embed [MacAppExtensionConfig] pointing to [appexDir] and [entitlementsFile]. */
    val extensionConfig: MacAppExtensionConfig,
)

@OptIn(ExperimentalNucleusPackagingApi::class)
internal object MacWidgetsStep {
    fun prepare(
        config: PackagingConfig,
        request: MacWidgetsRequest,
        services: PackagingServices,
    ): MacWidgetsResult {
        val widgets = config.nativeDistributions.macOS.widgets
        val entitlementsText = request.appEntitlementsFile?.takeIf { it.isFile }?.readText()
        MacWidgetsPackaging.appGroupWarning(widgets.appGroupId, entitlementsText)?.let(services.logger::warn)

        val archDir =
            when (request.arch) {
                TargetArch.Arm64 -> "aarch64"
                TargetArch.X64 -> "x64"
            }
        MacWidgetsPackaging.assemble(
            widgets = widgets,
            appBundleId = request.appBundleId,
            version = request.appVersion,
            arch = archDir,
            runtimeJars = request.runtimeJars,
            outputDir = request.outputDir,
        )
        val extConfig = MacWidgetsPackaging.appExtensionConfig(request.outputDir)
        return MacWidgetsResult(
            appexDir = File(extConfig.path),
            entitlementsFile = File(requireNotNull(extConfig.entitlementsFile)),
            extensionConfig = extConfig,
        )
    }
}
