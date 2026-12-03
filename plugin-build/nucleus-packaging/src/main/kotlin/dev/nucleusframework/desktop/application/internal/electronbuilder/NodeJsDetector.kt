/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal.electronbuilder

import dev.nucleusframework.packaging.NucleusLogger
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentOS
import java.io.File
import java.io.IOException

/** Locates and validates system Node.js, npm, and npx executables. */
public object NodeJsDetector {
    private const val MIN_NODE_MAJOR_VERSION = 18

    /** Locates the Node.js executable on the system or at [customNodePath]. */
    public fun detectNode(
        customNodePath: String? = null,
        logger: NucleusLogger? = null,
    ): File? {
        if (customNodePath != null) {
            val custom = File(customNodePath)
            if (custom.exists() && custom.canExecute()) {
                logger?.info("Using custom Node.js path: ${custom.absolutePath}")
                return custom
            }
            logger?.warn("Custom Node.js path not found or not executable: $customNodePath")
        }

        val nodeName = if (currentOS == OS.Windows) "node.exe" else "node"
        return findInPath(nodeName, logger)
    }

    /** Locates `npx` next to [customNodePath] or on `PATH`. */
    public fun detectNpx(
        customNodePath: String? = null,
        logger: NucleusLogger? = null,
    ): File? = detectSibling(if (currentOS == OS.Windows) "npx.cmd" else "npx", customNodePath, logger)

    /** Locates `npm` next to [customNodePath] or on `PATH`. */
    public fun detectNpm(
        customNodePath: String? = null,
        logger: NucleusLogger? = null,
    ): File? = detectSibling(if (currentOS == OS.Windows) "npm.cmd" else "npm", customNodePath, logger)

    private fun detectSibling(
        executableName: String,
        customNodePath: String?,
        logger: NucleusLogger?,
    ): File? {
        if (customNodePath != null) {
            val dir = File(customNodePath)
            val parent = if (dir.isFile) dir.parentFile else dir
            val candidate = parent?.resolve(executableName)
            if (candidate != null && candidate.exists() && candidate.canExecute()) {
                return candidate
            }
        }
        return findInPath(executableName, logger)
    }

    /** Returns the installed Node.js version string (e.g. `"v22.14.0"`), or `null` on failure. */
    public fun getNodeVersion(node: File): String? =
        try {
            val process =
                ProcessBuilder(node.absolutePath, "--version")
                    .redirectErrorStream(true)
                    .start()
            val version =
                process.inputStream
                    .bufferedReader()
                    .readText()
                    .trim()
            process.waitFor()
            if (process.exitValue() == 0) version else null
        } catch (
            @Suppress("SwallowedException") e: IOException,
        ) {
            null
        }

    /** Returns `true` when [versionString] is Node.js 18 or newer. */
    public fun isNodeVersionSupported(versionString: String): Boolean {
        val version = versionString.removePrefix("v")
        val major = version.split(".").firstOrNull()?.toIntOrNull() ?: return false
        return major >= MIN_NODE_MAJOR_VERSION
    }

    private fun findInPath(
        executableName: String,
        logger: NucleusLogger? = null,
    ): File? {
        val pathEnv = System.getenv("PATH") ?: return null
        val separator = if (currentOS == OS.Windows) ";" else ":"
        val result =
            pathEnv.split(separator).firstNotNullOfOrNull { dir ->
                File(dir, executableName).takeIf { it.exists() && it.canExecute() }
            }
        if (result != null) {
            logger?.info("Found $executableName at: ${result.absolutePath}")
        } else {
            logger?.warn("$executableName not found in PATH")
        }
        return result
    }
}
