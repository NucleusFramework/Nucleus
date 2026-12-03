package dev.nucleusframework.cli.core

/**
 * Fatal error raised by any Nucleus CLI packaging stage with an explicit process exit code.
 */
class NucleusCliException(
    message: String,
    val exitCode: Int = 1,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** Throws a [NucleusCliException] with [message] and optional [exitCode] / [cause]. */
internal fun cliFail(
    message: String,
    exitCode: Int = 1,
    cause: Throwable? = null,
): Nothing = throw NucleusCliException(message, exitCode, cause)
