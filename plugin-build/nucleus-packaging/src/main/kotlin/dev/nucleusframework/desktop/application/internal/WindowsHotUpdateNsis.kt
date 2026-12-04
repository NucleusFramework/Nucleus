package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.NucleusLogger
import java.io.File

/**
 * NSIS hooks that let electron-builder's installer run as a hot update, next to a running app laid
 * out by [WindowsHotUpdateLayout].
 */
internal object WindowsHotUpdateNsis {
    private val HOOKS = listOf("customCheckAppRunning", "customRemoveFiles")

    val MACROS: String =
        """
        |; --- Nucleus hot update (see WindowsHotUpdateNsis) ---
        |!ifmacrondef customCheckAppRunning
        |  !include "getProcessInfo.nsh"
        |  Var pid
        |
        |  !macro customCheckAppRunning
        |    ReadEnvStr ${'$'}R0 NUCLEUS_HOT_UPDATE
        |    ${'$'}{if} ${'$'}R0 != "1"
        |      !insertmacro IS_POWERSHELL_AVAILABLE
        |      !insertmacro _CHECK_APP_RUNNING
        |    ${'$'}{endIf}
        |  !macroend
        |!endif
        |
        |!ifmacrondef customRemoveFiles
        |  !macro customRemoveFiles
        |    ReadEnvStr ${'$'}R0 NUCLEUS_HOT_UPDATE
        |    ${'$'}{if} ${'$'}R0 == "1"
        |    ${'$'}{andIf} ${'$'}{isUpdated}
        |      DetailPrint "Hot update: the running version keeps its files"
        |    ${'$'}{else}
        |      ${'$'}{if} ${'$'}{isUpdated}
        |        CreateDirectory "${'$'}PLUGINSDIR\old-install"
        |
        |        Push ""
        |        Call un.atomicRMDir
        |        Pop ${'$'}R0
        |
        |        ${'$'}{if} ${'$'}R0 != 0
        |          DetailPrint "File is busy, aborting: ${'$'}R0"
        |
        |          Push ""
        |          Call un.restoreFiles
        |          Pop ${'$'}R0
        |
        |          Abort `Can't rename "${'$'}INSTDIR" to "${'$'}PLUGINSDIR\old-install".`
        |        ${'$'}{endif}
        |      ${'$'}{endif}
        |
        |      SetOutPath ${'$'}TEMP
        |      RMDir /r ${'$'}INSTDIR
        |    ${'$'}{endIf}
        |  !macroend
        |!endif
        |
        """.trimMargin()

    /** Warns when [userInclude] defines a hook the hot update needs, since it then takes over. */
    fun warnOnConflicts(
        userInclude: File,
        logger: NucleusLogger,
    ) {
        val text = runCatching { userInclude.readText() }.getOrDefault("")
        val overridden = HOOKS.filter { Regex("""!macro\s+$it\b""").containsMatchIn(text) }
        if (overridden.isNotEmpty()) {
            logger.warn(
                "nsis.includeScript defines ${overridden.joinToString()}; Nucleus keeps yours, so hot " +
                    "updates only work if it honours NUCLEUS_HOT_UPDATE=1 (leave the running app and " +
                    "its files alone); otherwise the app updates the classic way, closing during the install.",
            )
        }
    }
}
