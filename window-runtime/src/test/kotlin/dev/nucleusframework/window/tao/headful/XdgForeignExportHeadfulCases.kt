package dev.nucleusframework.window.tao.headful

import androidx.compose.runtime.remember
import dev.nucleusframework.window.tao.LocalTaoWindow
import dev.nucleusframework.window.tao.XdgForeignExport
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * #1109 — `exportXdgForeignHandle` on a window without an `xdg_toplevel` (not
 * mapped yet, or hidden) is a fatal protocol error on wlroots compositors
 * ("surface must be an xdg_toplevel", exit on GDK `Error 71`): it must answer
 * `null` without sending the request, and export normally once mapped. Run it
 * under Phoc or sway as well, compositors differ in what they refuse.
 */
internal object XdgForeignExportHeadfulCases {
    fun all(): List<TaoWindowTestCase> = listOf(exportBeforeMapIsNull())

    private fun exportBeforeMapIsNull(): TaoWindowTestCase {
        val calls = AtomicInteger(0)
        val early = AtomicReference<XdgForeignExport?>(null)
        return TaoWindowTestCase(
            name = "#1109 xdg_foreign export of an unmapped window is null, not a protocol error",
            skip = ::waylandSkipReason,
            content = {
                val taoWindow = LocalTaoWindow.current
                remember(taoWindow) {
                    // The initial composition runs before the window is shown.
                    if (taoWindow != null && calls.getAndIncrement() == 0) {
                        early.set(taoWindow.exportXdgForeignHandle(EXPORT_TIMEOUT_MS))
                    }
                }
            },
            driver = {
                awaitUntil("export called from the initial composition") { calls.get() > 0 }
                check(early.get() == null) { "an unmapped window must not be exported" }

                awaitUntil("window mapped") { bounds() != null }
                settle()
                checkNotNull(window.exportXdgForeignHandle()) { "no export once mapped" }.close()

                // Hiding destroys the xdg_toplevel while the GdkWindow stays realized.
                window.hide()
                settle()
                check(window.exportXdgForeignHandle(EXPORT_TIMEOUT_MS) == null) {
                    "a hidden window must not be exported"
                }

                window.show()
                settle()
                checkNotNull(window.exportXdgForeignHandle()) { "no export once shown again" }.close()
            },
        )
    }

    private const val EXPORT_TIMEOUT_MS = 1_000L
}
