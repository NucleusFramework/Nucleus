package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.MacAppExtension
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.tasks.AbstractPrepareMacWidgetsExtensionTask
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.jdkArch
import dev.nucleusframework.internal.utils.uppercaseFirstChar
import org.gradle.api.tasks.TaskProvider
import java.io.File

/** The task assembling the widget extension of `macOS { widgets { } }`, and its `appExtensions` entry. */
internal class MacWidgetsExtension(
    val task: TaskProvider<AbstractPrepareMacWidgetsExtensionTask>,
    val extension: MacAppExtension,
)

/**
 * Registers the task assembling the widget extension of this build type, when widgets are declared.
 * Called while the packaging tasks are registered, never from a task's configuration action:
 * Gradle refuses to register a task there (#1081).
 */
internal fun JvmApplicationContext.registerMacWidgetsExtension() {
    val widgets = app.nativeDistributions.macOS.widgets
    if (widgets.definitions.isEmpty()) return
    if (macWidgetsExtensionTaskName in project.tasks.names) return
    tasks.register<AbstractPrepareMacWidgetsExtensionTask>(
        taskNameAction = "prepare",
        taskNameObject = "macWidgetsExtension",
    ) {
        description = "Assembles the WidgetKit extension of macOS { widgets { } }"
        this.widgets.set(widgets)
        appBundleId.set(macAppBundleId())
        appVersion.set(packageVersionFor(TargetFormat.Dmg))
        arch.set(
            app.javaHomeProvider.map {
                if (jdkArch(File(it)) == Arch.Arm64) "aarch64" else "x64"
            },
        )
        useAppRuntimeFiles { (runtimeJars, _) -> this.runtimeJars.from(runtimeJars) }
        appEntitlements.set(app.nativeDistributions.macOS.entitlementsFile)
        outputDir.set(macWidgetsOutputDir())
    }
}

/**
 * The widget extension of this build type, registered by [registerMacWidgetsExtension], or `null`
 * when no widget is declared.
 */
internal fun JvmApplicationContext.macWidgetsExtension(): MacWidgetsExtension? {
    if (app.nativeDistributions.macOS.widgets.definitions.isEmpty()) return null
    val task = project.tasks.named(macWidgetsExtensionTaskName, AbstractPrepareMacWidgetsExtensionTask::class.java)
    return MacWidgetsExtension(task, MacWidgetsPackaging.appExtension(macWidgetsOutputDir()))
}

private val JvmApplicationContext.macWidgetsExtensionTaskName
    get() = "prepare${buildType.classifier.uppercaseFirstChar()}MacWidgetsExtension"

private fun JvmApplicationContext.macWidgetsOutputDir() = appTmpDir.get().dir("macos-widgets").asFile

/** The app's bundle id as the packaging tasks write it: `bundleID`, else the main class's package. */
private fun JvmApplicationContext.macAppBundleId() =
    project.provider {
        app.nativeDistributions.macOS.bundleID
            ?: app.mainClass?.substringBeforeLast(".")
            ?: error("macOS widgets need macOS { bundleID } (or a main class in a package)")
    }

/** The app extensions to embed: the DSL's, plus the widget extension when widgets are declared. */
internal fun JvmApplicationContext.macAppExtensionsWithWidgets(): List<MacAppExtension> =
    app.nativeDistributions.macOS.appExtensions.extensions + listOfNotNull(macWidgetsExtension()?.extension)
