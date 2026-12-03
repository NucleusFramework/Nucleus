package dev.nucleusframework.packaging

import java.io.File

/**
 * Minimal build-system-agnostic external process runner injected by packaging adapters.
 *
 * The Gradle plugin bridges this to `ExecOperations` (keeping configuration-cache safety), the CLI
 * bridges it to its `ProcessRunner`, and standalone consumers can use [ProcessBuilderExecutor].
 */
@ExperimentalNucleusPackagingApi
public fun interface ProcessExecutor {
    /**
     * Executes [command] in optional [workingDir] with additional [environment] entries, capturing
     * stdout, stderr, and combined output into [ProcessResult].
     */
    public fun exec(
        command: List<String>,
        workingDir: File?,
        environment: Map<String, String>,
    ): ProcessResult
}

/** Result of running an external process via [ProcessExecutor]. */
@ExperimentalNucleusPackagingApi
public data class ProcessResult(
    val exitCode: Int,
    val output: String,
    val stdout: String = output,
    val stderr: String = "",
) {
    /** True when the process exited with status 0. */
    public val succeeded: Boolean get() = exitCode == 0
}

/** Default [ProcessExecutor] implementation backed directly by [ProcessBuilder]. */
@ExperimentalNucleusPackagingApi
public object ProcessBuilderExecutor : ProcessExecutor {
    override fun exec(
        command: List<String>,
        workingDir: File?,
        environment: Map<String, String>,
    ): ProcessResult {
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
        return ProcessResult(exitCode = exitCode, output = combined, stdout = outText, stderr = errText)
    }
}
