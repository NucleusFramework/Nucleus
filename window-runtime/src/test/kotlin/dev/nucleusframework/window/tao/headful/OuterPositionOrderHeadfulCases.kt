package dev.nucleusframework.window.tao.headful

import kotlin.math.abs

/**
 * The last position a window is asked for wins, whichever way it was asked.
 *
 * `setOuterPosition` is queued on the event loop and, on Windows,
 * `setOuterPositionPx` moves the window at once. A queued move landing after the
 * immediate one put satellites back beside the place their parent had before it
 * was moved, for good: the follow logic took it for the user's own drag.
 */
internal object OuterPositionOrderHeadfulCases {
    fun all(): List<TaoWindowTestCase> =
        listOf(
            TaoWindowTestCase(
                name = "outer position: a move asked for in pixels is not undone by an older queued one",
                skip = ::workspaceSkipReason,
            ) {
                awaitUntil("window mapped") { window.hasRealFramePx() }
                settle()
                // Both in one turn of the loop, so the first is still queued.
                window.setOuterPosition(OLDER_DP, OLDER_DP)
                check(window.isMoveQueued) { "the first move is expected to be queued" }
                window.setOuterPositionPx(NEWER_PX, NEWER_PX)
                awaitUntil("no move is left in the queue") { !window.isMoveQueued }
                settle(SETTLE_AFTER_MAP_MILLIS)
                val rect = requireNotNull(bounds())
                check(abs(rect[0] - NEWER_PX) <= TOLERANCE_PX && abs(rect[1] - NEWER_PX) <= TOLERANCE_PX) {
                    "the window went to (${rect[0]}, ${rect[1]}), not to the last position asked for ($NEWER_PX)"
                }
            },
        )

    private const val OLDER_DP = 40.0
    private const val NEWER_PX = 180
    private const val TOLERANCE_PX = 8L
}
