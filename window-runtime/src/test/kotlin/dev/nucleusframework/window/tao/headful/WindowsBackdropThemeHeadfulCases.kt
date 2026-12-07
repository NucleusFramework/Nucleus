package dev.nucleusframework.window.tao.headful

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.Color
import dev.nucleusframework.window.WindowBackground
import dev.nucleusframework.window.WindowsBackdrop
import dev.nucleusframework.window.WindowsBackdropStyle
import dev.nucleusframework.window.tao.LocalRequestedTransparentBackground
import dev.nucleusframework.window.tao.ffi.NativeTaoBridge
import dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDecoBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/** Headful cases for the light/dark of the Windows backdrop material. */
internal object WindowsBackdropThemeHeadfulCases {
    private val isWindows: Boolean =
        System.getProperty("os.name", "").lowercase().contains("win")

    fun all(): List<TaoWindowTestCase> = listOf(windowsBackdropFollowsSystemThemeUnderTransparentBackground())

    /**
     * #1054: an app showing Mica through a fully transparent background must
     * get the OS theme's material. A transparent colour's RGB is invisible, so
     * its luminance says nothing — yet it used to pick the material: the usual
     * `Color.Transparent` (black RGB) kept Mica dark on a light system. The
     * invisible colour here is chosen with the RGB that contradicts the OS
     * theme, so the case fails on either theme while the bug is there. The
     * material's theme is read back from DWM (`DWMWA_USE_IMMERSIVE_DARK_MODE`).
     *
     * Then the live path, without touching the user's settings: the OS-theme
     * state is flipped in-process (the material must follow), and a real
     * `WM_SETTINGCHANGE("ImmersiveColorSet")` sent from another process must
     * make the WndProc re-read the registry and bring the real theme back.
     */
    fun windowsBackdropFollowsSystemThemeUnderTransparentBackground(): TaoWindowTestCase {
        val systemDark = isWindows && readWindowsAppsUseDarkTheme()
        val ready = AtomicBoolean(false)
        return TaoWindowTestCase(
            name = "#1054 WindowsBackdrop follows the OS theme under a transparent background",
            skip = { if (!isWindows) "Windows-only backdrop probe" else null },
            content = {
                // Alpha 0 with the RGB of the opposite theme.
                WindowBackground(if (systemDark) Color.White.copy(alpha = 0f) else Color.Transparent)
                WindowsBackdrop(WindowsBackdropStyle.Mica)
                val transparency = LocalRequestedTransparentBackground.current
                LaunchedEffect(transparency) {
                    if (transparency == null) return@LaunchedEffect
                    snapshotFlow { transparency.value }.collect { if (it) ready.set(true) }
                }
            },
            driver = {
                awaitUntil("window mapped") { bounds() != null }
                awaitUntil("backdrop armed") { ready.get() }
                settle(300)
                val hwnd = NativeTaoBridge.nativeHwndHandle(window.handle)
                check(NativeTaoWindowsDecoBridge.nativeIsBackdropActive(hwnd)) { "backdrop not active" }
                val materialDark = NativeTaoWindowsDecoBridge.nativeIsImmersiveDarkMode(hwnd)
                System.err.println("[#1054] systemDark=$systemDark materialDark=$materialDark")
                check(materialDark == systemDark) {
                    "Mica is ${if (materialDark) "dark" else "light"} on a " +
                        "${if (systemDark) "dark" else "light"} system under a transparent background (#1054)"
                }

                NativeTaoWindowsDecoBridge.onSystemThemeChanged(!systemDark)
                awaitUntil("material follows a live OS theme change") {
                    NativeTaoWindowsDecoBridge.nativeIsImmersiveDarkMode(hwnd) == !systemDark
                }

                // Off the Tao thread: SendMessage blocks until this window's
                // WndProc, run by the Tao thread, has answered.
                val sent =
                    withContext(Dispatchers.IO) {
                        sendImmersiveColorSetChange(hwnd)
                    }
                check(sent) { "WM_SETTINGCHANGE could not be sent" }
                awaitUntil("WM_SETTINGCHANGE re-reads the OS theme") {
                    NativeTaoWindowsDecoBridge.systemDarkMode.value == systemDark &&
                        NativeTaoWindowsDecoBridge.nativeIsImmersiveDarkMode(hwnd) == systemDark
                }
            },
        )
    }

    /**
     * Sends `WM_SETTINGCHANGE` with `"ImmersiveColorSet"` — what Windows
     * broadcasts on a light/dark switch — to [hwnd] alone, from a PowerShell
     * process (cross-process, so the string is marshalled as for the real one).
     */
    private fun sendImmersiveColorSetChange(hwnd: Long): Boolean {
        val script =
            """
            Add-Type -Namespace N -Name U -MemberDefinition '[DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern IntPtr SendMessageTimeoutW(IntPtr h, uint m, UIntPtr w, string l, uint f, uint t, out UIntPtr r);'
            ${'$'}r = [UIntPtr]::Zero
            ${'$'}ok = [N.U]::SendMessageTimeoutW([IntPtr]$hwnd, 0x1A, [UIntPtr]::Zero, 'ImmersiveColorSet', 2, 5000, [ref]${'$'}r)
            if (${'$'}ok -eq [IntPtr]::Zero) { exit 1 }
            """.trimIndent()
        val process =
            // Encoded: the Windows command line would strip the script's quotes.
            ProcessBuilder(
                "powershell",
                "-NoProfile",
                "-NonInteractive",
                "-EncodedCommand",
                Base64
                    .getEncoder()
                    .encodeToString(script.toByteArray(Charsets.UTF_16LE)),
            ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        val exit = process.waitFor()
        if (exit != 0) System.err.println("[#1054] SendMessageTimeout failed: $output")
        return exit == 0
    }

    /** The current user's `AppsUseLightTheme`, read through `reg.exe` (test-only). */
    private fun readWindowsAppsUseDarkTheme(): Boolean {
        val process =
            ProcessBuilder(
                "reg",
                "query",
                "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
                "/v",
                "AppsUseLightTheme",
            ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor()
        return Regex("AppsUseLightTheme\\s+REG_DWORD\\s+0x0*([0-9a-fA-F]+)")
            .find(output)
            ?.groupValues
            ?.get(1) == "0"
    }
}
