package dev.nucleusframework.cli.config

import dev.nucleusframework.cli.core.NucleusCliException
import dev.nucleusframework.desktop.application.dsl.PublishMode
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.EffectiveOptimizations
import dev.nucleusframework.desktop.application.internal.NucleusOptimization
import dev.nucleusframework.packaging.PackagingConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.File

/** Command-line overrides merged on top of a loaded [NucleusConfig]. */
data class CliOverrides(
    val mainClass: String? = null,
    val mainJar: String? = null,
    val classpathDir: String? = null,
    val classpathFile: String? = null,
    val uberJar: String? = null,
    val appResourcesDir: String? = null,
    val outputDir: String? = null,
    val javaHome: String? = null,
    val version: String? = null,
    val packageName: String? = null,
    val targetFormats: List<TargetFormat>? = null,
    val release: Boolean = false,
    val publishMode: PublishMode? = null,
    val skipBuild: Boolean = false,
    val graalvmEnabled: Boolean? = null,
    val graalvmHeadless: Boolean? = null,
)

/** Loaded configuration together with the project directory used to resolve relative paths. */
data class LoadedConfig(
    val config: NucleusConfig,
    val projectDir: File,
    val sourceFile: File?,
)

/**
 * Loads `nucleus.toml`, `nucleus.yaml`, `nucleus.yml`, or `nucleus.json` (or JSON on stdin via
 * `--config -`), expands `${env.VAR}` / `${env.VAR:-default}` placeholders, applies CLI overrides,
 * and resolves effective Nucleus optimization settings.
 */
object ConfigLoader {
    private val defaultFilenames = listOf("nucleus.toml", "nucleus.yaml", "nucleus.yml", "nucleus.json")
    private val envPattern = Regex("""\$\{env\.([A-Za-z_][A-Za-z0-9_]*)(?::-(.*?))?}""")

    private val json =
        Json {
            ignoreUnknownKeys = false
            isLenient = true
            coerceInputValues = true
        }

    /** Discovers and loads a configuration from [explicitPath] or [workingDir]. */
    fun load(
        explicitPath: String?,
        workingDir: File,
        overrides: CliOverrides = CliOverrides(),
        env: Map<String, String> = System.getenv(),
    ): LoadedConfig {
        val (rawElement, projectDir, sourceFile) = readRawConfig(explicitPath, workingDir)
        val interpolated = interpolateEnv(rawElement, env)
        val parsed =
            try {
                json.decodeFromJsonElement<NucleusConfig>(interpolated)
            } catch (e: kotlinx.serialization.SerializationException) {
                val origin = sourceFile?.absolutePath ?: "<stdin>"
                throw NucleusCliException("Failed to decode config '$origin': ${e.message}", cause = e)
            } catch (e: IllegalArgumentException) {
                val origin = sourceFile?.absolutePath ?: "<stdin>"
                throw NucleusCliException("Failed to decode config '$origin': ${e.message}", cause = e)
            }
        val merged = applyOverrides(parsed, overrides)
        return LoadedConfig(merged, projectDir, sourceFile)
    }

    /** Parses a raw TOML, YAML, or JSON string into a [NucleusConfig] (primarily for tests). */
    fun parseString(
        content: String,
        format: String,
        env: Map<String, String> = System.getenv(),
    ): NucleusConfig {
        val raw = parseByExtension(content, format)
        val interpolated = interpolateEnv(raw, env)
        return json.decodeFromJsonElement(interpolated)
    }

    /** Resolves effective per-knob [EffectiveOptimizations] respecting the master switch. */
    fun resolveOptimizations(app: PackagingConfig): EffectiveOptimizations {
        val opt = app.optimization
        return NucleusOptimization.resolve(
            master = app.nucleusOptimization,
            serialGc = opt.serialGc,
            compactHeap = opt.compactHeap,
            singleJar = opt.singleJar,
            idleGc = opt.idleGc,
            lastJdk = opt.lastJdk,
            partialRedraw = opt.partialRedraw,
            mallocArenas = opt.mallocArenas,
        )
    }

    private fun readRawConfig(
        explicitPath: String?,
        workingDir: File,
    ): Triple<JsonElement, File, File?> {
        if (explicitPath == "-") {
            val stdin = System.`in`.bufferedReader(Charsets.UTF_8).readText()
            return Triple(json.parseToJsonElement(stdin), workingDir, null)
        }
        val file =
            if (explicitPath != null) {
                val f = File(explicitPath)
                val resolved = if (f.isAbsolute) f else workingDir.resolve(explicitPath)
                if (!resolved.isFile) {
                    throw NucleusCliException("Config file not found: ${resolved.absolutePath}")
                }
                resolved
            } else {
                defaultFilenames.map { workingDir.resolve(it) }.firstOrNull { it.isFile }
            }

        if (file == null) {
            return Triple(JsonObject(emptyMap()), workingDir, null)
        }
        val content = file.readText(Charsets.UTF_8)
        val element = parseByExtension(content, file.extension.lowercase())
        return Triple(element, file.absoluteFile.parentFile ?: workingDir, file.absoluteFile)
    }

    private fun parseByExtension(
        content: String,
        ext: String,
    ): JsonElement =
        when (ext.lowercase()) {
            "toml" -> TomlParser.parse(content)
            "yaml", "yml" -> YamlParser.parse(content)
            "json" -> json.parseToJsonElement(content)
            else -> throw NucleusCliException("Unsupported config extension '.$ext'. Use .toml, .yaml, .yml, or .json")
        }

    private fun interpolateEnv(
        element: JsonElement,
        env: Map<String, String>,
    ): JsonElement =
        when (element) {
            is JsonObject -> JsonObject(element.mapValues { (_, v) -> interpolateEnv(v, env) })
            is JsonArray -> JsonArray(element.map { interpolateEnv(it, env) })
            is JsonPrimitive -> {
                if (!element.isString) {
                    element
                } else {
                    val replaced =
                        envPattern.replace(element.content) { match ->
                            val key = match.groupValues[1]
                            val fallback = match.groups[2]?.value
                            env[key] ?: fallback ?: ""
                        }
                    JsonPrimitive(replaced)
                }
            }
        }

    private fun applyOverrides(
        config: NucleusConfig,
        overrides: CliOverrides,
    ): NucleusConfig {
        val newBuild =
            config.build.copy(
                command = if (overrides.skipBuild) null else config.build.command,
                mainClass = overrides.mainClass ?: config.build.mainClass,
                mainJar = overrides.mainJar ?: config.build.mainJar,
                classpathDir = overrides.classpathDir ?: config.build.classpathDir,
                classpathFile = overrides.classpathFile ?: config.build.classpathFile,
                uberJar = overrides.uberJar ?: config.build.uberJar,
                appResourcesDir = overrides.appResourcesDir ?: config.build.appResourcesDir,
                outputDir = overrides.outputDir ?: config.build.outputDir,
            )
        val baseDist = config.application.nativeDistributions
        val newPublish =
            if (overrides.publishMode != null) {
                baseDist.publish.copy(publishMode = overrides.publishMode)
            } else {
                baseDist.publish
            }
        val newDist =
            baseDist.copy(
                packageVersion = overrides.version ?: baseDist.packageVersion,
                packageName = overrides.packageName ?: baseDist.packageName,
                targetFormats = overrides.targetFormats ?: baseDist.targetFormats,
                publish = newPublish,
            )
        val baseProguard = config.application.buildTypes.release.proguard
        val newBuildTypes =
            if (overrides.release) {
                config.application.buildTypes.copy(
                    release = config.application.buildTypes.release.copy(
                        proguard = baseProguard.copy(isEnabled = true),
                    ),
                )
            } else {
                config.application.buildTypes
            }
        val newGraalvm =
            config.application.graalvm.copy(
                isEnabled = overrides.graalvmEnabled ?: config.application.graalvm.isEnabled,
                headless = overrides.graalvmHeadless ?: config.application.graalvm.headless,
            )
        val newApp =
            config.application.copy(
                mainClass = overrides.mainClass ?: config.application.mainClass,
                javaHome = overrides.javaHome ?: config.application.javaHome,
                nativeDistributions = newDist,
                buildTypes = newBuildTypes,
                graalvm = newGraalvm,
            )
        return config.copy(build = newBuild, application = newApp)
    }
}
