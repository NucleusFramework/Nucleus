package dev.nucleusframework.core

import java.io.File

/** Result of running an external command via [CoreExec]. */
public data class CoreExecResult(
    val exitCode: Int,
    val output: String,
    val stdout: String = output,
    val stderr: String = "",
) {
    /** True when the process exited with status 0. */
    public val succeeded: Boolean get() = exitCode == 0
}

/**
 * Minimal build-system-agnostic external process runner.
 *
 * The Gradle plugin bridges this to `ExecOperations` (keeping configuration-cache safety), while
 * the CLI uses [ProcessBuilderCoreExec].
 */
public fun interface CoreExec {
    /**
     * Executes [command] in optional [workingDir] with additional [environment] entries, capturing
     * stdout, stderr, and combined output into [CoreExecResult].
     */
    public fun exec(
        command: List<String>,
        workingDir: File?,
        environment: Map<String, String>,
    ): CoreExecResult
}

/** Default [CoreExec] implementation backed directly by [ProcessBuilder]. */
public object ProcessBuilderCoreExec : CoreExec {
    override fun exec(
        command: List<String>,
        workingDir: File?,
        environment: Map<String, String>,
    ): CoreExecResult {
        val pb = ProcessBuilder(command)
        if (workingDir != null) pb.directory(workingDir)
        if (environment.isNotEmpty()) pb.environment().putAll(environment)
        val process = pb.start()
        var errText = ""
        val errThread =
            Thread {
                errText = process.errorStream.bufferedReader().use { it.readText() }
            }.apply {
                isDaemon = true
                start()
            }
        val outText = process.inputStream.bufferedReader().use { it.readText() }
        val exitCode = process.waitFor()
        errThread.join()
        val combined =
            buildString {
                if (outText.isNotEmpty()) append(outText)
                if (errText.isNotEmpty()) {
                    if (isNotEmpty()) append('\n')
                    append(errText)
                }
            }
        return CoreExecResult(exitCode = exitCode, output = combined, stdout = outText, stderr = errText)
    }
}
