package resizelagdemo

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import dev.nucleusframework.application.DecoratedWindow
import dev.nucleusframework.application.NucleusApplicationScope
import kotlin.random.Random

@Composable
internal fun NucleusApplicationScope.GraphicsRecoveryWindows() {
    RecoveryWindow("Recovery A", WindowPosition(100.dp, 100.dp), Color(0xFF2060C0))
    RecoveryWindow("Recovery B", WindowPosition(540.dp, 100.dp), Color(0xFF167D63))
    RecoveryWindow("Recovery Floating", WindowPosition(300.dp, 160.dp), Color(0xFFC33C5D), floating = true)
}

@Composable
private fun NucleusApplicationScope.RecoveryWindow(
    title: String,
    position: WindowPosition,
    color: Color,
    floating: Boolean = false,
) {
    val nativePopup = title == "Recovery A" && System.getenv("RESIZE_LAG_RECOVERY_POPUP") == "1"
    DecoratedWindow(
        onCloseRequest = ::exitApplication,
        title = title,
        state = rememberWindowState(position = position, size = DpSize(400.dp, 230.dp)),
        alwaysOnTop = floating,
        undecorated = floating,
        transparent = floating,
        nativePopupLayers = nativePopup,
    ) {
        RecoveryContent(title, color, floating)
        if (nativePopup) {
            Popup(alignment = Alignment.TopStart) {
                RecoveryContent("Recovery Popup", Color(0xFF43328D), floating = true, popup = true)
            }
        }
    }
}

@Composable
private fun RecoveryContent(
    title: String,
    color: Color,
    floating: Boolean,
    popup: Boolean = false,
) {
    val identity = remember { Random.nextInt() }
    var tick by remember { mutableIntStateOf(0) }
    val lastLoggedTick = remember { intArrayOf(-120) }
    LaunchedEffect(Unit) {
        while (true) withFrameNanos { tick++ }
    }

    val size = if (popup) Modifier.size(175.dp, 44.dp) else Modifier.fillMaxSize()
    Box(
        modifier =
            size
                .drawWithContent {
                    drawContent()
                    if (tick - lastLoggedTick[0] >= 120) {
                        lastLoggedTick[0] = tick
                        println("RECOVERY_FRAME window=$title state=$identity tick=$tick")
                    }
                }.then(if (floating) Modifier else Modifier.background(color)),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            "$title: $tick",
            Modifier.background(color).padding(12.dp),
            style = TextStyle(color = Color.White),
        )
    }
}
