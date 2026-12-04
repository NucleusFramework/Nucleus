package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.packaging.DistributionsConfig
import dev.nucleusframework.packaging.ExperimentalNucleusPackagingApi
import dev.nucleusframework.packaging.NucleusLogger
import java.io.File

/**
 * Generates the NSIS include script (`nucleus-installer.nsh`) combining user includes, AOT JAR
 * timestamp pinning, URL protocol registry hooks, `%APPDATA%\<runtimeAppId>` uninstall cleanup, and
 * Windows hot-update hooks.
 */
@OptIn(ExperimentalNucleusPackagingApi::class)
internal object NsisIncludeBuilder {
    val CUSTOM_INSTALL_MACRO: Regex = Regex("""!macro\s+customInstall\b""")

    /**
     * Generates `nucleus-installer.nsh` in [outputDir], or `null` when nothing needs an include.
     */
    @Suppress("LongParameterList")
    fun generateNsisInclude(
        dist: DistributionsConfig,
        projectDir: File?,
        appDir: File,
        outputDir: File,
        hotUpdateLayout: Boolean,
        runtimeAppId: String?,
        logger: NucleusLogger,
    ): File? {
        val userInclude =
            dist.windows.nsis.include?.let {
                if (projectDir != null) resolvePath(projectDir, it) else File(it)
            }
        val aotJarDir = aotJarDirOrNull(appDir)
        val nucleusMacros =
            nucleusNsisMacros(
                dist = dist,
                runtimeAppId = runtimeAppId,
                hasUserInclude = userInclude != null,
                pinAotJars = aotJarDir != null,
                logger = logger,
            )
        if (nucleusMacros == null && !hotUpdateLayout && aotJarDir == null && userInclude == null) return null

        val script =
            buildString {
                if (userInclude != null) {
                    if (hotUpdateLayout) WindowsHotUpdateNsis.warnOnConflicts(userInclude, logger)
                    if (aotJarDir != null) warnIfCustomInstallSkipsAotPinning(userInclude, logger)
                    appendLine("!include \"${userInclude.absolutePath}\"")
                    appendLine()
                }
                appendLine(aotJarDir?.let { AotJarTimestamps.nsisMacros(it) } ?: AotJarTimestamps.NSIS_NO_OP_MACRO)
                nucleusMacros?.let { appendLine(it) }
                if (hotUpdateLayout) append(WindowsHotUpdateNsis.MACROS)
                if (aotJarDir != null) {
                    appendLine("!ifmacrondef customInstall")
                    appendLine("  !macro customInstall")
                    appendLine("    !insertmacro ${AotJarTimestamps.NSIS_MACRO}")
                    appendLine("  !macroend")
                    appendLine("!endif")
                }
            }

        val nshFile = File(outputDir, "nucleus-installer.nsh")
        nshFile.parentFile.mkdirs()
        // Write with a UTF-8 BOM so makensis detects the encoding and keeps non-ASCII protocol names intact.
        nshFile.writeText("\uFEFF$script", Charsets.UTF_8)
        logger.info("Generated NSIS include script at ${nshFile.absolutePath}")
        return nshFile
    }

    /**
     * [appId] when it is a plain file name — safe to append to `$APPDATA\` in `RMDir /r`.
     */
    fun appDataDirNameOrNull(appId: String): String? =
        appId.takeIf { it.isNotEmpty() && sanitizeFileName(it) == it }

    /**
     * Emits the removal of `%APPDATA%\<dirName>` under the exact condition electron-builder's
     * `uninstaller.nsh` removes its own app data directories.
     */
    fun StringBuilder.appendAppDataRemoval(dirName: String) {
        val nsisDirName = dirName.replace("$", "$$")
        appendLine("  # Nucleus: NucleusApp.appId data directory (deleteAppDataOnUninstall)")
        appendLine("  StrCpy \$R2 \"0\"")
        appendLine("  ClearErrors")
        appendLine("  \${GetParameters} \$R0")
        appendLine("  \${GetOptions} \$R0 \"--delete-app-data\" \$R1")
        appendLine("  \${if} \${Errors}")
        appendLine("    \${ifNot} \${isUpdated}")
        appendLine("      StrCpy \$R2 \"1\"")
        appendLine("    \${endIf}")
        appendLine("  \${else}")
        appendLine("    StrCpy \$R2 \"1\"")
        appendLine("  \${endIf}")
        appendLine("  \${if} \$R2 == \"1\"")
        appendLine("    \${if} \$installMode == \"all\"")
        appendLine("      SetShellVarContext current")
        appendLine("    \${endIf}")
        appendLine("    RMDir /r \"\$APPDATA\\$nsisDirName\"")
        appendLine("    \${if} \$installMode == \"all\"")
        appendLine("      SetShellVarContext all")
        appendLine("    \${endIf}")
        appendLine("  \${endIf}")
    }

    private fun aotJarDirOrNull(appDir: File): String? =
        appDir
            .walk()
            .firstOrNull { it.isFile && it.name == CoreAotCache.AOT_CACHE_FILENAME }
            ?.parentFile
            ?.relativeTo(appDir)
            ?.path
            ?.replace('/', '\\')

    private fun warnIfCustomInstallSkipsAotPinning(
        userInclude: File,
        logger: NucleusLogger,
    ) {
        val text = userInclude.readText()
        if (CUSTOM_INSTALL_MACRO.containsMatchIn(text) && AotJarTimestamps.NSIS_MACRO !in text) {
            logger.warn(
                "nsis.includeScript declares customInstall: add `!insertmacro ${AotJarTimestamps.NSIS_MACRO}` " +
                    "to it, or the installed app's AOT cache is refused (the installer resets the JARs' " +
                    "modification times). The macro is always defined, empty without an AOT cache.",
            )
        }
    }

    private fun nucleusNsisMacros(
        dist: DistributionsConfig,
        runtimeAppId: String?,
        hasUserInclude: Boolean,
        pinAotJars: Boolean,
        logger: NucleusLogger,
    ): String? {
        val appDataDir =
            runtimeAppId
                ?.takeIf { dist.windows.nsis.deleteAppDataOnUninstall }
                ?.let { appDataDirNameOrNull(it) }
        val protocols = (dist.urlProtocols + dist.windows.urlProtocols).distinctBy { it.name }
        if (protocols.isEmpty() && appDataDir == null) return null

        if (hasUserInclude) {
            if (protocols.isNotEmpty()) {
                logger.warn(
                    "URL protocol handlers are declared but a custom nsis.includeScript is set; " +
                        "skipping automatic protocol registration. Register the schemes yourself " +
                        "in a customInstall macro inside your include script.",
                )
            }
            if (appDataDir != null) {
                logger.warn(
                    "deleteAppDataOnUninstall is set but a custom nsis.includeScript is set; " +
                        "%APPDATA%\\$appDataDir (NucleusApp.appId) is only removed if electron-builder " +
                        "derives the same name. Remove it yourself in a customUnInstall macro " +
                        "inside your include script.",
                )
            }
            return null
        }

        val handlers =
            protocols
                .flatMap { protocol ->
                    val friendlyName = protocol.name.takeIf { it.isNotBlank() } ?: dist.appName
                    protocol.schemes
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .map { scheme -> scheme to (friendlyName ?: scheme) }
                }.distinctBy { it.first }
        if (handlers.isEmpty() && appDataDir == null) return null

        val script =
            buildString {
                if (handlers.isNotEmpty()) {
                    appendLine("!macro customInstall")
                    if (pinAotJars) appendLine("  !insertmacro ${AotJarTimestamps.NSIS_MACRO}")
                    for ((scheme, friendlyName) in handlers) {
                        val key = "Software\\Classes\\$scheme"
                        appendLine("  DetailPrint \"Registering $scheme:// URL handler\"")
                        appendLine("  DeleteRegKey SHELL_CONTEXT \"$key\"")
                        appendLine("  WriteRegStr SHELL_CONTEXT \"$key\" \"\" \"URL:$friendlyName\"")
                        appendLine("  WriteRegStr SHELL_CONTEXT \"$key\" \"URL Protocol\" \"\"")
                        appendLine(
                            "  WriteRegStr SHELL_CONTEXT \"$key\\DefaultIcon\" \"\" " +
                                "\"\$INSTDIR\\\${APP_EXECUTABLE_FILENAME},0\"",
                        )
                        appendLine(
                            "  WriteRegStr SHELL_CONTEXT \"$key\\shell\\open\\command\" \"\" " +
                                "'\"\$INSTDIR\\\${APP_EXECUTABLE_FILENAME}\" \"%1\"'",
                        )
                    }
                    appendLine("!macroend")
                    appendLine()
                }
                appendLine("!macro customUnInstall")
                if (handlers.isNotEmpty()) {
                    appendLine("  \${ifNot} \${isUpdated}")
                    for ((scheme, _) in handlers) {
                        appendLine("    DeleteRegKey SHELL_CONTEXT \"Software\\Classes\\$scheme\"")
                    }
                    appendLine("  \${endIf}")
                }
                if (appDataDir != null) appendAppDataRemoval(appDataDir)
                appendLine("!macroend")
            }

        logger.info(
            "NSIS macros: schemes ${handlers.joinToString { it.first }}; app data ${appDataDir.orEmpty()}",
        )
        return script
    }
}
