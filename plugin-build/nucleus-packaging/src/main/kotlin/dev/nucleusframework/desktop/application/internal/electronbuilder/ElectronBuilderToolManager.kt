/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal.electronbuilder

import dev.nucleusframework.packaging.NucleusLogger
import dev.nucleusframework.packaging.ProcessExecutor
import dev.nucleusframework.packaging.ProcessResult
import java.io.File

/** Parameters for invoking `electron-builder` via [ElectronBuilderToolManager]. */
public data class ElectronBuilderInvocation(
    val configFile: File,
    val prepackagedDir: File,
    val outputDir: File,
    val targets: List<String>,
    val extraConfigArgs: List<String> = emptyList(),
    val node: File,
    val npm: File,
    val toolDir: File,
    val environment: Map<String, String> = emptyMap(),
    val publishFlag: String = "never",
)

/**
 * Provisions the pinned `electron-builder` toolchain via `npm ci --ignore-scripts` from the
 * embedded `package.json` / `package-lock.json` and invokes it with `--prepackaged`.
 */
public class ElectronBuilderToolManager(
    private val exec: ProcessExecutor,
    private val logger: NucleusLogger,
) {
    /** Pinned toolchain version constants and embedded resource reader. */
    public companion object {
        /** Pinned electron-builder version matching the embedded `package-lock.json`. */
        public const val ELECTRON_BUILDER_VERSION: String = "26.18.1"

        /** Classpath directory holding the pinned toolchain manifest and lock file. */
        public const val TOOLCHAIN_RESOURCE_DIR: String = "/nucleus/electron-builder"

        /** Toolchain `package.json` filename. */
        public const val PACKAGE_JSON: String = "package.json"

        /** Toolchain `package-lock.json` filename. */
        public const val PACKAGE_LOCK_JSON: String = "package-lock.json"

        private const val CLI_RELATIVE_PATH = "node_modules/electron-builder/cli.js"
        private const val PREPACKAGED_ELECTRON_VERSION = "33.0.0"
        private const val MAX_INSTALL_ATTEMPTS = 3

        /** Reads one of the embedded toolchain files from the classpath. */
        public fun readToolchainResource(name: String): String {
            val path = "$TOOLCHAIN_RESOURCE_DIR/$name"
            val stream =
                ElectronBuilderToolManager::class.java.getResourceAsStream(path)
                    ?: error("Embedded electron-builder toolchain file is missing from the classpath: $path")
            return stream.use { it.readBytes().toString(Charsets.UTF_8) }
        }
    }

    /**
     * Provisions the pinned toolchain into [ElectronBuilderInvocation.toolDir] if needed and
     * runs `electron-builder` for [invocation].
     */
    public fun invoke(invocation: ElectronBuilderInvocation) {
        require(invocation.configFile.exists()) {
            "electron-builder config not found: ${invocation.configFile.absolutePath}"
        }
        require(invocation.prepackagedDir.exists()) {
            "Prepackaged app directory not found: ${invocation.prepackagedDir.absolutePath}"
        }

        invocation.outputDir.mkdirs()

        val cli = provisionCli(invocation)

        val args =
            buildList {
                add(cli.absolutePath)
                add("--prepackaged")
                add(invocation.prepackagedDir.absolutePath)
                add("--config")
                add(invocation.configFile.absolutePath)
                add("--config.electronVersion=$PREPACKAGED_ELECTRON_VERSION")
                addAll(invocation.extraConfigArgs)
                add("--publish")
                add(invocation.publishFlag)
                addAll(invocation.targets)
                add("--project")
                add(invocation.outputDir.absolutePath)
            }

        logger.info("Running electron-builder: ${invocation.node.absolutePath} ${args.joinToString(" ")}")

        val result =
            run(
                executable = invocation.node,
                args = args,
                workingDir = invocation.outputDir,
                environment = invocation.environment,
            )
        if (!result.succeeded) {
            error(
                failureMessage(
                    what = "electron-builder",
                    command = "${invocation.node.absolutePath} ${args.joinToString(" ")}",
                    result = result,
                ),
            )
        }
    }

    /**
     * Installs the pinned toolchain into [ElectronBuilderInvocation.toolDir] if needed and returns
     * `electron-builder`'s CLI entry point (`cli.js`).
     */
    public fun provisionCli(invocation: ElectronBuilderInvocation): File {
        val toolDir = invocation.toolDir
        val cli = File(toolDir, CLI_RELATIVE_PATH)

        val manifestChanged = stageToolchainManifest(toolDir)
        if (cli.isFile && !manifestChanged) {
            logger.info("Reusing provisioned electron-builder toolchain at ${toolDir.absolutePath}")
            return cli
        }

        logger.lifecycle(
            "Provisioning electron-builder $ELECTRON_BUILDER_VERSION from the pinned lock file " +
                "(npm ci --ignore-scripts) into ${toolDir.absolutePath}",
        )
        installToolchain(invocation)

        if (!cli.isFile) {
            error(
                "electron-builder was installed but its CLI is missing at ${cli.absolutePath}. " +
                    "The embedded package-lock.json may no longer match electron-builder " +
                    "$ELECTRON_BUILDER_VERSION — regenerate it with " +
                    "scripts/update-electron-builder-lock.sh.",
            )
        }
        return cli
    }

    private fun stageToolchainManifest(toolDir: File): Boolean {
        toolDir.mkdirs()
        var changed = false
        for (name in listOf(PACKAGE_JSON, PACKAGE_LOCK_JSON)) {
            val target = File(toolDir, name)
            val embedded = readToolchainResource(name)
            if (!target.isFile || target.readText() != embedded) {
                target.writeText(embedded)
                changed = true
            }
        }
        return changed
    }

    private fun installToolchain(invocation: ElectronBuilderInvocation) {
        val args =
            listOf(
                "ci",
                "--ignore-scripts",
                "--no-audit",
                "--no-fund",
                "--no-progress",
                "--loglevel=error",
            )

        for (attempt in 1..MAX_INSTALL_ATTEMPTS) {
            val result =
                run(
                    executable = invocation.npm,
                    args = args,
                    workingDir = invocation.toolDir,
                    environment = invocation.environment,
                )
            if (result.succeeded) return

            val errorText = result.stderr.ifBlank { result.output }
            if (errorText.contains("ECOMPROMISED") && attempt < MAX_INSTALL_ATTEMPTS) {
                logger.lifecycle(
                    "npm ECOMPROMISED error on attempt $attempt/$MAX_INSTALL_ATTEMPTS, " +
                        "cleaning npm cache and retrying...",
                )
                cleanNpmCache(invocation)
                continue
            }

            error(
                failureMessage(
                    what =
                        "npm ci for the pinned electron-builder toolchain " +
                            "(a mismatch against package-lock.json integrity hashes also fails here)",
                    command = "${invocation.npm.absolutePath} ${args.joinToString(" ")}",
                    result = result,
                ),
            )
        }
    }

    private fun cleanNpmCache(invocation: ElectronBuilderInvocation) {
        val cacheDir = invocation.environment["NPM_CONFIG_CACHE"] ?: return
        val dir = File(cacheDir)
        if (dir.isDirectory) {
            dir.deleteRecursively()
            dir.mkdirs()
        }
    }

    private fun run(
        executable: File,
        args: List<String>,
        workingDir: File,
        environment: Map<String, String>,
    ): ProcessResult {
        val result = exec.exec(listOf(executable.absolutePath) + args, workingDir, environment)
        if (result.stdout.isNotBlank()) {
            logger.info(result.stdout)
        }
        return result
    }

    private fun failureMessage(
        what: String,
        command: String,
        result: ProcessResult,
    ): String =
        buildString {
            appendLine("$what failed with exit code ${result.exitCode}")
            appendLine("Command: $command")
            if (result.stderr.isNotBlank()) {
                appendLine("Stderr:")
                appendLine(result.stderr)
            }
            if (result.stdout.isNotBlank()) {
                appendLine("Stdout:")
                appendLine(result.stdout)
            }
        }
}
