package dev.nucleusframework.desktop.application.internal

import java.io.File

/**
 * Shared `@argfile` escaping and writing helpers for `java`, `native-image`, and `jpackage`
 * argument files across the Gradle plugin and CLI.
 */
public object CoreArgFile {
    /** Escapes and quotes a single argument token for `@argfile` syntax. */
    public fun escapeToken(arg: String): String {
        require('\n' !in arg && '\r' !in arg) { "Argfile token must not contain newlines: $arg" }
        val needsQuoting = arg.isEmpty() || arg.any { it.isWhitespace() || it == '"' || it == '\\' }
        if (!needsQuoting) return arg
        val escaped = arg.replace("\\", "\\\\").replace("\"", "\\\"")
        return "\"$escaped\""
    }

    /** Writes [args] as UTF-8 escaped tokens (one per line) to [file]. */
    public fun writeArgFile(
        file: File,
        args: Iterable<String>,
    ) {
        file.parentFile?.mkdirs()
        file.bufferedWriter(Charsets.UTF_8).use { writer ->
            for (arg in args) {
                writer.write(escapeToken(arg))
                writer.write("\n")
            }
        }
    }
}
