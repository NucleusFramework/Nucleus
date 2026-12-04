package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.internal.APP_EXECUTABLE_TYPE
import dev.nucleusframework.desktop.application.internal.APP_ID
import dev.nucleusframework.desktop.application.internal.APP_RESOURCES_DIR
import dev.nucleusframework.desktop.application.internal.EXECUTABLE_TYPE_DEV
import dev.nucleusframework.desktop.application.internal.EffectiveOptimizations
import dev.nucleusframework.desktop.application.internal.NucleusDebugFlags
import dev.nucleusframework.desktop.application.internal.NucleusOptimization
import dev.nucleusframework.desktop.application.internal.defaultDesktopJvmArgs
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import java.io.File

/**
 * Explicit inputs for [NucleusPackaging.runJvmArgs], used by build-system adapters to configure
 * development `run` tasks (`JavaExec`, Kotlin Toolchain `run`, CLI launch, etc.).
 */
@ExperimentalNucleusPackagingApi
public data class RunJvmArgsRequest(
    /** Fallback application name when `packageName` / `appName` are unset (e.g. `project.name`). */
    val fallbackAppName: String,
    /** Optional project root used to resolve relative asset paths (such as `macOS.iconFile`). */
    val projectDir: File? = null,
    /** Optional prepared application resources directory injected as `compose.application.resources.dir`. */
    val appResourcesDir: File? = null,
    /** Target desktop OS for platform-specific flags (`--add-opens`, macOS Dock properties, `app.id`). */
    val targetOs: TargetOs = TargetOs.current(),
    /** Optional ad-hoc debug switch names (`tint`, `stats`, `verify`, `recomposition`). */
    val debugSwitches: Set<String> = emptySet(),
    /** Optional extra `-Dkey=value` system properties (e.g. updater simulation switches). */
    val extraSystemProperties: Map<String, String> = emptyMap(),
)

@OptIn(ExperimentalNucleusPackagingApi::class)
internal object RunJvmArgsStep {
    fun resolveOptimizations(config: PackagingConfig): EffectiveOptimizations =
        NucleusOptimization.resolve(
            master = config.nucleusOptimization,
            serialGc = config.optimization.serialGc,
            compactHeap = config.optimization.compactHeap,
            singleJar = config.optimization.singleJar,
            idleGc = config.optimization.idleGc,
            lastJdk = config.optimization.lastJdk,
            partialRedraw = config.optimization.partialRedraw,
            mallocArenas = config.optimization.mallocArenas,
        )

    fun effectiveJvmArgs(config: PackagingConfig): List<String> {
        val opt = resolveOptimizations(config)
        val explicitArgs = config.jvmArgs
        return buildList {
            val hasExplicitGc = explicitArgs.any { it.startsWith("-XX:+Use") && it.endsWith("GC") }
            if (!hasExplicitGc) {
                NucleusOptimization.resolveGarbageCollector(config.garbageCollector, opt)?.let {
                    addAll(it.jvmArgs)
                }
            }
            addAll(NucleusOptimization.optimizationJvmFlags(opt, explicitArgs))
            addAll(explicitArgs)
        }
    }

    fun computeRunJvmArgs(
        config: PackagingConfig,
        request: RunJvmArgsRequest,
        services: PackagingServices,
    ): List<String> {
        val opt = resolveOptimizations(config)
        val dist = config.nativeDistributions
        val appProps =
            AppPropertiesStep.resolve(
                config = config,
                request =
                    AppPropertiesRequest(
                        fallbackAppName = request.fallbackAppName,
                        targetOs = request.targetOs,
                    ),
            )
        val explicitArgs = config.jvmArgs

        return buildList {
            addAll(
                defaultDesktopJvmArgs(
                    includeNativeAccess = true,
                    existingArgs = explicitArgs,
                    targetOS = request.targetOs.toInternalOs(),
                ),
            )
            val hasExplicitGc = explicitArgs.any { it.startsWith("-XX:+Use") && it.endsWith("GC") }
            if (!hasExplicitGc) {
                NucleusOptimization.resolveGarbageCollector(config.garbageCollector, opt)?.let {
                    addAll(it.jvmArgs)
                }
            }
            add("-D$APP_EXECUTABLE_TYPE=$EXECUTABLE_TYPE_DEV")
            add("-D$APP_ID=${appProps.appId}")
            request.extraSystemProperties.forEach { (key, value) -> add("-D$key=$value") }

            if (request.targetOs == TargetOs.MacOS) {
                val dockName = appProps.appName ?: request.fallbackAppName
                add("-Dapple.awt.application.name=$dockName")
                val rawIcon = dist.macOS.iconFile?.takeIf { it.isNotBlank() }
                if (rawIcon != null) {
                    val iconFile =
                        if (request.projectDir != null) {
                            resolvePath(request.projectDir, rawIcon)
                        } else {
                            File(rawIcon)
                        }
                    add("-Xdock:icon=$iconFile")
                }
            }

            addAll(explicitArgs)
            addAll(NucleusOptimization.optimizationJvmFlags(opt, explicitArgs))
            addAll(
                NucleusDebugFlags.resolve(
                    debug = config.debug,
                    partialRedrawEnabled = opt.partialRedraw,
                    requestedSwitches = request.debugSwitches,
                    logger = services.logger,
                ),
            )

            request.appResourcesDir?.let { resourcesDir ->
                add("-D$APP_RESOURCES_DIR=${resourcesDir.absolutePath}")
                dist.splashImage?.takeIf { it.isNotBlank() }?.let { splash ->
                    val splashFile = resourcesDir.resolve(splash)
                    if (splashFile.exists()) {
                        add("-splash:${splashFile.absolutePath}")
                    }
                }
            }
        }
    }
}
