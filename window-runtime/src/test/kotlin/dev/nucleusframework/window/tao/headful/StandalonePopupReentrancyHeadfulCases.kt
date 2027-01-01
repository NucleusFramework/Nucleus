package dev.nucleusframework.window.tao.headful

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import dev.nucleusframework.window.tao.TaoStandalonePopup
import dev.nucleusframework.window.tao.isTaoStandalonePopupAvailable

/**
 * #1097: a state write in a window's layout pass ran a whole frame of an open [TaoStandalonePopup] inside that pass,
 * and with it `Snapshot.sendApplyNotifications()`, once per write. The popup must neither apply the snapshot there nor
 * stop painting because its frames are posted instead.
 */
internal object StandalonePopupReentrancyHeadfulCases {
    fun all(): List<TaoWindowTestCase> = listOf(writesInWindowLayout())

    private fun writesInWindowLayout(): TaoWindowTestCase {
        val tick = mutableIntStateOf(0)
        val written = mutableIntStateOf(0)
        val popupDraws = intArrayOf(0)
        var layouts = 0
        var inLayout = false
        var appliesInLayout = 0
        return TaoWindowTestCase(
            name = "#1097 state writes in a window's layout do not re-enter a standalone popup",
            skip = { if (!isTaoStandalonePopupAvailable()) "no standalone popup on this system" else null },
            content = {
                LaunchedEffect(Unit) { while (true) withFrameNanos { tick.intValue++ } }
                Box(
                    Modifier.fillMaxSize().layout { measurable, constraints ->
                        val placeable = measurable.measure(constraints)
                        layout(placeable.width, placeable.height) {
                            tick.intValue
                            inLayout = true
                            repeat(WRITES_PER_LAYOUT) { written.intValue++ }
                            inLayout = false
                            layouts++
                            placeable.place(0, 0)
                        }
                    },
                )
            },
            applicationContent = {
                TaoStandalonePopup(
                    visible = true,
                    position = WindowPosition.Absolute(POPUP_X, POPUP_Y),
                    size = DpSize(POPUP_SIZE, POPUP_SIZE),
                    focusable = false,
                ) {
                    val frame = remember { mutableIntStateOf(0) }
                    LaunchedEffect(Unit) { while (true) withFrameNanos { frame.intValue++ } }
                    Box(
                        Modifier.fillMaxSize().background(Color.Red).drawBehind {
                            frame.intValue
                            popupDraws[0]++
                        },
                    )
                }
            },
        ) {
            val observer = Snapshot.registerApplyObserver { _, _ -> if (inLayout) appliesInLayout++ }
            try {
                awaitUntil("window mapped") { window.hasRealFramePx() }
                awaitUntil(
                    "the window lays out and the popup paints",
                    detail = { "layouts=$layouts popupDraws=${popupDraws[0]} appliesInLayout=$appliesInLayout" },
                ) { layouts >= MIN_FRAMES && popupDraws[0] >= MIN_FRAMES }
                println("  layouts=$layouts popupDraws=${popupDraws[0]} appliesInLayout=$appliesInLayout")
                check(appliesInLayout == 0) {
                    "$appliesInLayout snapshot applies ran inside the window's layout ($layouts layouts)"
                }
            } finally {
                observer.dispose()
            }
        }
    }

    private const val WRITES_PER_LAYOUT = 50
    private const val MIN_FRAMES = 60
    private val POPUP_X = 40.dp
    private val POPUP_Y = 40.dp
    private val POPUP_SIZE = 120.dp
}
