package dev.nucleusframework.window.tao.headful

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.window.tao.TaoWindow
import dev.nucleusframework.window.tao.workspace.DragGhostWindow
import kotlin.math.abs

/**
 * macOS: a drag ghost is a child of the window it is dragged out of, which is
 * what keeps it in that window's fullscreen Space (#1132).
 *
 * The Space itself cannot be asserted here: an unpackaged run keeps an
 * ownerless ghost in place too. What only holds while the native link is there
 * is that AppKit moves the ghost along with its owner.
 */
internal object DragGhostOwnerHeadfulCases {
    fun all(): List<TaoWindowTestCase> = listOf(ghostIsAChildOfItsOwner())

    private fun ghostIsAChildOfItsOwner(): TaoWindowTestCase {
        val ghostWindow = mutableStateOf<TaoWindow?>(null)
        val ghostRect = mutableStateOf<Rect?>(null)
        return TaoWindowTestCase(
            name = "macos a drag ghost is owned by the window it is dragged out of",
            skip = { if (Platform.Current != Platform.MacOS) "macOS only" else null },
            windowState = workspaceParentWindowState(),
            size = DpSize(PARENT_W_DP.dp, PARENT_H_DP.dp),
            applicationContent = { windows ->
                ghostRect.value?.let { rect ->
                    DragGhostWindow(
                        screenRectPx = rect,
                        scaleFactor = windows.window?.scaleFactor ?: 1f,
                        title = "Ghost",
                        compositionLocalContext = null,
                        macOwner = windows.window,
                    ) {
                        val self = window
                        SideEffect { ghostWindow.value = self }
                        Box(Modifier.fillMaxSize().background(Color.Magenta))
                    }
                }
            },
            driver = {
                awaitUntil("owner mapped") { window.hasRealFramePx() }
                settle(SETTLE_AFTER_MAP_MILLIS)
                val scale = window.scaleFactor
                val owner = requireNotNull(bounds())
                val requested =
                    Rect(
                        Offset(owner[0] + GHOST_INSET_DP * scale, owner[1] + GHOST_INSET_DP * scale),
                        Size(SATELLITE_W_DP * scale, SATELLITE_H_DP * scale),
                    )
                ghostRect.value = requested
                awaitUntil("the ghost is where the drag put it, not where its owner is") {
                    val now = ghostWindow.value?.outerBoundsPx() ?: return@awaitUntil false
                    abs(now[0] - requested.left) <= FOLLOW_TOLERANCE_PX &&
                        abs(now[1] - requested.top) <= FOLLOW_TOLERANCE_PX
                }
                settle(SETTLE_AFTER_MAP_MILLIS)

                val before = requireNotNull(ghostWindow.value?.outerBoundsPx())
                window.setOuterPosition(owner[0] / scale + MOVE_DELTA_DP, owner[1] / scale + MOVE_DELTA_DP)
                val moved = MOVE_DELTA_DP * scale
                awaitUntil("the ghost moved along with its owner") {
                    val now = ghostWindow.value?.outerBoundsPx() ?: return@awaitUntil false
                    abs(now[0] - before[0] - moved) <= FOLLOW_TOLERANCE_PX &&
                        abs(now[1] - before[1] - moved) <= FOLLOW_TOLERANCE_PX
                }
                ghostRect.value = null
            },
        )
    }

    private const val GHOST_INSET_DP = 60f
}
