package dev.nucleusframework.cli.commands

import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.NucleusCliException
import java.io.File

/** Detected external build system used to generate tailored `nucleus.toml`/`yaml`/`json` defaults. */
internal data class DetectedBuildSystem(
    val name: String,
    val buildCommand: String,
    val inputField: String,
    val inputValue: String,
    val appName: String,
)

/**
 * Implements `nucleus init` — auto-detects Maven, Amper, Bazel, Mill, sbt, or generic JVM projects
 * and scaffolds a ready-to-use `nucleus.toml`, `nucleus.yaml`, or `nucleus.json`.
 */
internal object InitCommand {
    /** Generates a Nucleus config file in [projectDir] in [format] (`toml`, `yaml`, or `json`). */
    fun run(
        projectDir: File,
        format: String,
        force: Boolean,
        logger: CliLogger,
    ): File {
        val ext =
            when (format.lowercase()) {
                "toml" -> "toml"
                "yaml", "yml" -> "yaml"
                "json" -> "json"
                else -> throw NucleusCliException("Unsupported init format '$format'. Use toml, yaml, or json.")
            }
        val target = projectDir.resolve("nucleus.$ext")
        if (target.exists() && !force) {
            throw NucleusCliException("${target.name} already exists (pass --force to overwrite)")
        }

        val detected = detectBuildSystem(projectDir)
        val content =
            when (ext) {
                "toml" -> renderToml(detected)
                "yaml" -> renderYaml(detected)
                else -> renderJson(detected)
            }
        target.writeText(content)
        logger.lifecycle("Detected build system: ${detected.name}")
        logger.lifecycle("Created ${target.absolutePath}")
        return target
    }

    /** Inspects [dir] for build descriptors from Maven, Amper, Bazel, Mill, sbt, or generic JVM builds. */
    internal fun detectBuildSystem(dir: File): DetectedBuildSystem {
        val appName =
            dir.canonicalFile.name
                .replace(Regex("[^A-Za-z0-9_-]"), "-")
                .ifBlank { "my-app" }
        return when {
            dir.resolve("module.yaml").isFile || dir.resolve("project.yaml").isFile -> {
                val useLegacyAmper = dir.resolve("amper").isFile && !dir.resolve("kotlin").isFile
                val cmd = if (useLegacyAmper) "./amper package" else "./kotlin package"
                val moduleName = dir.canonicalFile.name
                DetectedBuildSystem(
                    name = if (useLegacyAmper) "JetBrains Amper" else "Kotlin Toolchain (Amper)",
                    buildCommand = cmd,
                    inputField = "uberJar",
                    inputValue = "build/tasks/_${moduleName}_executableJarJvm/$moduleName-jvm-executable.jar",
                    appName = appName,
                )
            }
            dir.resolve("pom.xml").isFile ->
                DetectedBuildSystem(
                    name = "Apache Maven",
                    buildCommand = "mvn -q package dependency:copy-dependencies -DoutputDirectory=target/lib",
                    inputField = "classpathDir",
                    inputValue = "target/lib",
                    appName = appName,
                )
            dir.resolve("MODULE.bazel").isFile ||
                dir.resolve("BUILD.bazel").isFile ||
                dir.resolve("WORKSPACE").isFile ->
                DetectedBuildSystem(
                    name = "Bazel",
                    buildCommand = "bazel build //:app_deploy.jar",
                    inputField = "uberJar",
                    inputValue = "bazel-bin/app_deploy.jar",
                    appName = appName,
                )
            dir.resolve("build.mill").isFile || dir.resolve("build.sc").isFile ->
                DetectedBuildSystem(
                    name = "Mill",
                    buildCommand = "mill app.assembly",
                    inputField = "uberJar",
                    inputValue = "out/app/assembly.dest/out.jar",
                    appName = appName,
                )
            dir.resolve("build.sbt").isFile ->
                DetectedBuildSystem(
                    name = "sbt",
                    buildCommand = "sbt assembly",
                    inputField = "uberJar",
                    inputValue = "target/scala-3/app-assembly.jar",
                    appName = appName,
                )
            else ->
                DetectedBuildSystem(
                    name = "Generic JVM / kotlinc",
                    buildCommand = "",
                    inputField = "classpathDir",
                    inputValue = "build/libs",
                    appName = appName,
                )
        }
    }

    private fun renderToml(d: DetectedBuildSystem): String =
        buildString {
            appendLine("# Nucleus Desktop Packaging Configuration (${d.name})")
            appendLine("# Generate JSON Schema for IDE autocompletion: nucleus schema > nucleus.schema.json")
            appendLine()
            appendLine("[build]")
            if (d.buildCommand.isNotBlank()) appendLine("command = \"${d.buildCommand}\"")
            appendLine("${d.inputField} = \"${d.inputValue}\"")
            appendLine("outputDir = \"build/nucleus\"")
            appendLine()
            appendLine("[application]")
            appendLine("mainClass = \"com.example.MainKt\"")
            appendLine("nucleusOptimization = false")
            appendLine()
            appendLine("[application.nativeDistributions]")
            appendLine("packageName = \"${d.appName}\"")
            appendLine("appName = \"${d.appName}\"")
            appendLine("packageVersion = \"1.0.0\"")
            appendLine("vendor = \"Example Corp\"")
            appendLine("homepage = \"https://example.com\"")
            appendLine("description = \"Desktop application packaged with Nucleus CLI\"")
            appendLine("targetFormats = [\"deb\", \"rpm\", \"AppImage\", \"dmg\", \"nsis\", \"tar.gz\"]")
            appendLine()
            appendLine("[application.nativeDistributions.linux]")
            appendLine("appCategory = \"Utility\"")
            appendLine("debMaintainer = \"dev@example.com\"")
        }

    private fun renderYaml(d: DetectedBuildSystem): String =
        buildString {
            appendLine("# yaml-language-server: \$schema=./nucleus.schema.json")
            appendLine("# Nucleus Desktop Packaging Configuration (${d.name})")
            appendLine("build:")
            if (d.buildCommand.isNotBlank()) appendLine("  command: \"${d.buildCommand}\"")
            appendLine("  ${d.inputField}: \"${d.inputValue}\"")
            appendLine("  outputDir: \"build/nucleus\"")
            appendLine()
            appendLine("application:")
            appendLine("  mainClass: \"com.example.MainKt\"")
            appendLine("  nucleusOptimization: false")
            appendLine("  nativeDistributions:")
            appendLine("    packageName: \"${d.appName}\"")
            appendLine("    appName: \"${d.appName}\"")
            appendLine("    packageVersion: \"1.0.0\"")
            appendLine("    vendor: \"Example Corp\"")
            appendLine("    description: \"Desktop application packaged with Nucleus CLI\"")
            appendLine("    targetFormats:")
            appendLine("      - \"deb\"")
            appendLine("      - \"rpm\"")
            appendLine("      - \"AppImage\"")
            appendLine("      - \"dmg\"")
            appendLine("      - \"nsis\"")
            appendLine("      - \"tar.gz\"")
        }

    private fun renderJson(d: DetectedBuildSystem): String =
        buildString {
            appendLine("{")
            appendLine("  \"build\": {")
            if (d.buildCommand.isNotBlank()) appendLine("    \"command\": \"${d.buildCommand}\",")
            appendLine("    \"${d.inputField}\": \"${d.inputValue}\",")
            appendLine("    \"outputDir\": \"build/nucleus\"")
            appendLine("  },")
            appendLine("  \"application\": {")
            appendLine("    \"mainClass\": \"com.example.MainKt\",")
            appendLine("    \"nativeDistributions\": {")
            appendLine("      \"packageName\": \"${d.appName}\",")
            appendLine("      \"appName\": \"${d.appName}\",")
            appendLine("      \"packageVersion\": \"1.0.0\",")
            appendLine("      \"vendor\": \"Example Corp\",")
            appendLine("      \"targetFormats\": [\"deb\", \"rpm\", \"AppImage\", \"dmg\", \"nsis\", \"tar.gz\"]")
            appendLine("    }")
            appendLine("  }")
            appendLine("}")
        }
}
