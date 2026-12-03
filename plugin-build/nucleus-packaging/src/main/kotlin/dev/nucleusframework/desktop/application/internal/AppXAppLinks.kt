package dev.nucleusframework.desktop.application.internal

/**
 * Validates and normalizes `appLinks` host names shared by AppX and macOS packaging.
 */
public object AppLinkHostValidator {
    private val HOST = Regex("""^(\*\.)?([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]$""")

    /**
     * Trims, lowercases, deduplicates, and validates [declared] host names.
     *
     * @throws IllegalArgumentException if any entry is not a bare DNS host name (or `*.domain`).
     */
    public fun normalize(declared: List<String>): List<String> =
        declared
            .map { it.trim().lowercase() }
            .onEach { host ->
                require(HOST.matches(host)) {
                    "appLinks: \"$host\" is not a host name. Declare the bare host (\"example.com\", " +
                        "\"*.example.com\"), without scheme, port or path."
                }
            }.distinct()
}

/**
 * Turns `appLinks` hosts into the AppX `windows.appUriHandler` extension XML.
 */
public object AppXAppLinks {
    private const val UAP3 = "http://schemas.microsoft.com/appx/manifest/uap/windows10/3"
    private const val UAP5 = "http://schemas.microsoft.com/appx/manifest/uap/windows10/5"

    /**
     * Generates the `<uap3:Extension>` block declaring `windows.appUriHandler` entries for [hosts].
     */
    public fun extensionsXml(hosts: List<String>): String =
        buildString {
            appendLine()
            appendLine(
                "        <uap3:Extension xmlns:uap3=\"$UAP3\" xmlns:uap5=\"$UAP5\" Category=\"windows.appUriHandler\">",
            )
            appendLine("          <uap3:AppUriHandler>")
            for (host in hosts) {
                val prefix = if (host.startsWith("*.")) "uap5" else "uap3"
                appendLine("            <$prefix:Host Name=\"$host\" />")
            }
            appendLine("          </uap3:AppUriHandler>")
            appendLine("        </uap3:Extension>")
        }
}
