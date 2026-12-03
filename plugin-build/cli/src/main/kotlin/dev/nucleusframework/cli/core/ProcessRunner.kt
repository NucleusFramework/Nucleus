package dev.nucleusframework.cli.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/** Console echoing policy for external process execution. */
enum class LogMode {
    Always,
    Never,
    OnlyWhenVerbose,
}

/** Configuration for a single external command execution. */
data class ProcessSpec(
    val executable: File,
    val args: List<String> = emptyList(),
    val workingDir: File? = null,
    val environment: Map<String, String> = emptyMap(),
    val stdin: String? = null,
    val checkExitCode: Boolean = true,
    val logMode: LogMode = LogMode.OnlyWhenVerbose,
    val sensitiveArgs: Set<String> = emptySet(),
    val timeoutSeconds: Long? = null,
)

/** Outcome of running an external command via [ProcessRunner]. */
data class ProcessResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
)

/**
 * Executes external native/JVM tools (jlink, jpackage, node, electron-builder, native-image,
 * codesign, signtool, etc.) with structured logging, log-file capture on failure, stdin support,
 * timeout handling, and sensitive-argument redaction.
 */
class ProcessRunner(
    private val logger: CliLogger,
    private val logsDir: File,
) {
    /** Runs the process described by [spec] and returns its captured output and exit code. */
    fun run(spec: ProcessSpec): ProcessResult {
        logsDir.mkdirs()
        val command = listOf(spec.executable.absolutePath) + spec.args
        val redactedCmd =
            command.joinToString(" ") { arg ->
                if (arg in spec.sensitiveArgs) "****" else arg
            }
        logger.debug("Exec: $redactedCmd")

        val pb = ProcessBuilder(command)
        spec.workingDir?.let { pb.directory(it) }
        if (spec.environment.isNotEmpty()) {
            pb.environment().putAll(spec.environment)
        }

        val process = pb.start()
        if (spec.stdin != null) {
            process.outputStream.bufferedWriter().use { it.write(spec.stdin) }
        } else {
            process.outputStream.close()
        }

        val echo = shouldEcho(spec.logMode)
        val stdoutBuf = ByteArrayOutputStream()
        val stderrBuf = ByteArrayOutputStream()
        val outThread = streamToBuffer(process.inputStream, stdoutBuf, if (echo) System.out else null)
        val errThread = streamToBuffer(process.errorStream, stderrBuf, if (echo) System.err else null)

        val timedOut = awaitCompletion(process, spec.timeoutSeconds)
        outThread.join()
        errThread.join()

        val exitCode = if (timedOut) -1 else process.exitValue()
        val stdout = stdoutBuf.toString(Charsets.UTF_8)
        val stderr = stderrBuf.toString(Charsets.UTF_8)

        if (spec.checkExitCode && (timedOut || exitCode != 0)) {
            val stamp = LocalDateTime.now().format(STAMP_FORMAT)
            val base = "${spec.executable.nameWithoutExtension}-$stamp"
            val outFile = logsDir.resolve("$base-out.txt").apply { writeText(stdout) }
            val errFile = logsDir.resolve("$base-err.txt").apply { writeText(stderr) }
            throw NucleusCliException(
                buildString {
                    appendLine(if (timedOut) "External tool timed out:" else "External tool execution failed:")
                    appendLine("* Command: [$redactedCmd]")
                    appendLine("* Working dir: [${spec.workingDir?.absolutePath.orEmpty()}]")
                    appendLine("* Exit code: $exitCode")
                    appendLine("* Stdout log: ${outFile.absolutePath}")
                    appendLine("* Stderr log: ${errFile.absolutePath}")
                    val tail = (stderr.ifBlank { stdout }).trim().takeLast(ERROR_TAIL_CHARS)
                    if (tail.isNotEmpty()) {
                        appendLine("* Output tail:\n$tail")
                    }
                },
            )
        }
        return ProcessResult(exitCode = exitCode, stdout = stdout, stderr = stderr, timedOut = timedOut)
    }

    private fun shouldEcho(mode: LogMode): Boolean =
        when (mode) {
            LogMode.Always -> !logger.quiet
            LogMode.Never -> false
            LogMode.OnlyWhenVerbose -> logger.verbose && !logger.quiet
        }

    private fun awaitCompletion(
        process: Process,
        timeoutSeconds: Long?,
    ): Boolean {
        if (timeoutSeconds == null) {
            process.waitFor()
            return false
        }
        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(FORCE_KILL_WAIT_SECONDS, TimeUnit.SECONDS)
            return true
        }
        return false
    }

    private fun streamToBuffer(
        input: java.io.InputStream,
        buffer: ByteArrayOutputStream,
        tee: OutputStream?,
    ): Thread =
        Thread {
            val chunk = ByteArray(STREAM_BUFFER_SIZE)
            input.use { stream ->
                while (true) {
                    val read = stream.read(chunk)
                    if (read < 0) break
                    buffer.write(chunk, 0, read)
                    tee?.write(chunk, 0, read)
                    tee?.flush()
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

    private companion object {
        const val STREAM_BUFFER_SIZE = 8192
        const val ERROR_TAIL_CHARS = 1500
        const val FORCE_KILL_WAIT_SECONDS = 5L
        val STAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd-HH-mm-ss")
    }
}
