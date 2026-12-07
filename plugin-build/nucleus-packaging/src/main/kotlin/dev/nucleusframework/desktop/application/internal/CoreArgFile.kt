package dev.nucleusframework.desktop.application.internal

import java.io.File

/**
 * Shared `@argfile` escaping and writing helpers for `java`, `native-image`, and `jpackage`
 * argument files across the Gradle plugin and CLI.
 */
internal object CoreArgFile {
    /**
     * Quotes a single argument token for `@argfile` syntax, escaping backslashes and quotes.
     * Every token is quoted: the JDK tokenizer also treats `'` as a quote and a leading `#` as a
     * comment, so an unquoted `-Dvendor=O'Neil` would swallow the following lines.
     */
    fun escapeToken(arg: String): String {
        require('\n' !in arg && '\r' !in arg) { "Argfile token must not contain newlines: $arg" }
        val escaped = arg.replace("\\", "\\\\").replace("\"", "\\\"")
        return "\"$escaped\""
    }

    /** Writes [args] as UTF-8 escaped tokens (one per line) to [file]. */
    fun writeArgFile(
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
