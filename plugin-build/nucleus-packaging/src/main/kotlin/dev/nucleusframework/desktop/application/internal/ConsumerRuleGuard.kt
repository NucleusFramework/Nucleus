package dev.nucleusframework.desktop.application.internal

/**
 * Validates library ProGuard rule files before [ConsumerProguardRules] hands them to ProGuard:
 * a library rule file may only declare keep rules, conditions, attributes, warnings, and
 * assumptions ([ALLOWED_OPTIONS]). Any disallowed option or `@file` include is refused.
 */
public object ConsumerRuleGuard {
    /** What a library may declare: keep rules, conditions, attributes, warnings, assumptions. */
    public val ALLOWED_OPTIONS: Set<String> =
        setOf(
            "-keep",
            "-keepclassmembers",
            "-keepclasseswithmembers",
            "-keepnames",
            "-keepclassmembernames",
            "-keepclasseswithmembernames",
            "-if",
            "-keepattributes",
            "-keeppackagenames",
            "-keepparameternames",
            "-keepdirectories",
            "-keepkotlinmetadata",
            "-dontwarn",
            "-dontnote",
            "-assumenosideeffects",
            "-assumenoexternalsideeffects",
            "-assumenoescapingparameters",
            "-assumenoexternalreturnvalues",
            "-assumevalues",
            "-adaptclassstrings",
            "-adaptresourcefilenames",
            "-adaptresourcefilecontents",
        )

    private val TOKEN = Regex("""[{}();,]|[^\s{}();,]+""")
    private val CLASS_SPEC_OPTIONS =
        setOf(
            "-keep",
            "-keepclassmembers",
            "-keepclasseswithmembers",
            "-keepnames",
            "-keepclassmembernames",
            "-keepclasseswithmembernames",
            "-if",
            "-assumenosideeffects",
            "-assumenoexternalsideeffects",
            "-assumenoescapingparameters",
            "-assumenoexternalreturnvalues",
            "-assumevalues",
        )

    private val ANNOTATION_NAME = Regex("""[\p{L}_$*?][\p{L}\p{N}_$*?]*(\.[\p{L}_$*?][\p{L}\p{N}_$*?]*)*""")
    private val CLASS_SPEC_WORDS =
        setOf(
            "class",
            "interface",
            "enum",
            "public",
            "private",
            "protected",
            "final",
            "abstract",
            "static",
            "synthetic",
        )

    private val OPTION_PREFIX = Regex("^-[A-Za-z]*")

    /**
     * Returns any options in [rules] outside [ALLOWED_OPTIONS] (ignoring comments), plus `@file`
     * for includes, `quotes`, `non-ASCII`, and `#` for refused characters outside comments.
     */
    public fun disallowedOptions(rules: String): List<String> {
        val lines = rules.lines()
        val code = lines.map { it.substringBefore('#') }
        val found = LinkedHashSet(refusedCharacters(lines, code))
        val tokens = code.flatMap { line -> TOKEN.findAll(line).map { it.value } }
        var depth = 0
        var option: String? = null
        for ((index, token) in tokens.withIndex()) {
            when {
                token == "{" -> {
                    if (depth == 0 && option !in CLASS_SPEC_OPTIONS) found += "{"
                    depth++
                }
                token == "}" -> depth = maxOf(0, depth - 1)
                token.startsWith("-") && token.getOrNull(1)?.isDigit() != true -> {
                    val word = OPTION_PREFIX.find(token)?.value.orEmpty()
                    if (word !in ALLOWED_OPTIONS) found += word
                    if (depth == 0) option = word
                }
                token.startsWith("@") && depth == 0 && token != "@interface" -> {
                    val previous = tokens.getOrNull(index - 1)
                    if (!isClassAnnotation(previous, token, tokens.getOrNull(index + 1))) found += "@file"
                }
            }
        }
        return found.toList()
    }

    private fun refusedCharacters(
        lines: List<String>,
        code: List<String>,
    ): List<String> =
        buildList {
            if (lines.any { line -> line.indexOf('#').let { it > 0 && !line[it - 1].isWhitespace() } }) add("#")
            if (code.any { '\'' in it || '"' in it }) add("quotes")
            if (code.any { line -> line.any { it != '\t' && it !in ' '..'~' } }) add("non-ASCII")
        }

    private fun isClassAnnotation(
        previous: String?,
        token: String,
        next: String?,
    ): Boolean {
        if (!token.drop(1).matches(ANNOTATION_NAME) || next == null) return false
        if (previous == "extends" || previous == "implements") return next.matches(ANNOTATION_NAME)
        return next in CLASS_SPEC_WORDS || next.startsWith("@") || next.startsWith("!")
    }
}
