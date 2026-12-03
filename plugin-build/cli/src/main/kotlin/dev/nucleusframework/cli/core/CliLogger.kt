package dev.nucleusframework.cli.core

import dev.nucleusframework.packaging.NucleusLogger
import java.io.PrintStream

/**
 * Structured console logger for the Nucleus CLI with verbose and quiet verbosity modes.
 */
class CliLogger(
    val verbose: Boolean = false,
    val quiet: Boolean = false,
    private val out: PrintStream = System.out,
    private val err: PrintStream = System.err,
) : NucleusLogger {
    /** Logs a prominent stage lifecycle message unless quiet mode is enabled. */
    override fun lifecycle(message: String) {
        if (!quiet) {
            out.println("[nucleus] $message")
        }
    }

    /** Logs an informational message (shown in normal and verbose modes). */
    override fun info(message: String) {
        if (!quiet) {
            out.println("  $message")
        }
    }

    /** Logs a debug message only when verbose logging is active. */
    override fun debug(message: String) {
        if (verbose && !quiet) {
            out.println("  [debug] $message")
        }
    }

    /** Logs a warning message to stderr. */
    override fun warn(message: String) {
        err.println("[nucleus][WARN] $message")
    }

    /** Logs an error message to stderr. */
    override fun error(message: String) {
        err.println("[nucleus][ERROR] $message")
    }
}
