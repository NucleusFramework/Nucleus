package dev.nucleusframework.window.tao.headful

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.window.tao.ffi.NativeMetalBridge
import kotlinx.coroutines.delay
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Escape reaches Compose as one key-down and one key-up, like any other key
 * (#1129). A real key through the AWT Robot: AppKit gives Escape a path of its
 * own (`cancelOperation:`), below anything a dispatched event goes through.
 */
internal object EscapeKeyHeadfulCases {
    fun all(): List<TaoWindowTestCase> =
        listOf(
            escapeReachesTheContent(),
            escapeDismissesAPopup(nativePopupLayers = false),
            escapeDismissesAPopup(nativePopupLayers = true),
        )

    private fun escapeReachesTheContent(): TaoWindowTestCase {
        val seen = CopyOnWriteArrayList<String>()
        val focused = AtomicBoolean(false)
        return TaoWindowTestCase(
            name = "Escape reaches the content as a key-down and a key-up",
            skip = { if (Platform.Current == Platform.MacOS) null else "macOS only" },
            paintDefaultBackground = false,
            content = {
                val requester = remember { FocusRequester() }
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color(0xFF203040))
                        .onPreviewKeyEvent {
                            seen += "${it.type} ${it.key}"
                            false
                        }.focusRequester(requester)
                        .onFocusChanged { focused.set(it.isFocused) }
                        .focusable(),
                )
                LaunchedEffect(Unit) { requester.requestFocus() }
            },
        ) {
            window.focus()
            awaitUntil("window and content focused") { window.isFocused && focused.get() }
            // F5 first: it tells a lost Escape from a keyboard that never reached the window.
            stroke(KVK_F5)
            stroke(KVK_ESCAPE)

            val expected = listOf("KeyDown Key: F5", "KeyUp Key: F5", "KeyDown ${Key.Escape}", "KeyUp ${Key.Escape}")
            awaitUntil("F5 and Escape arrived", detail = { "events=$seen" }) { seen.size >= expected.size }
            settle()
            check(seen == expected) { "expected $expected, got $seen" }
        }
    }

    /**
     * Compose dismisses a focusable `Popup` through the window's back
     * navigation, so this fails when an unhandled Escape is not turned into one.
     */
    private fun escapeDismissesAPopup(nativePopupLayers: Boolean): TaoWindowTestCase {
        val shown = mutableStateOf(false)
        val popupFocused = AtomicBoolean(false)
        val consumeEscape = AtomicBoolean(true)
        val escapes = AtomicInteger()
        val dismissals = AtomicInteger()
        return TaoWindowTestCase(
            name = "an Escape nothing consumed dismisses a popup (nativePopupLayers=$nativePopupLayers)",
            skip = { if (Platform.Current == Platform.MacOS) null else "macOS only" },
            nativePopupLayers = nativePopupLayers,
            content = {
                if (shown.value) {
                    Popup(
                        alignment = Alignment.Center,
                        properties = PopupProperties(focusable = true),
                        onDismissRequest = {
                            dismissals.incrementAndGet()
                            shown.value = false
                        },
                    ) {
                        val requester = remember { FocusRequester() }
                        Box(
                            Modifier
                                .size(POPUP_SIZE)
                                .background(Color.White)
                                .onKeyEvent {
                                    if (it.type == KeyEventType.KeyDown) escapes.incrementAndGet()
                                    consumeEscape.get()
                                }.focusRequester(requester)
                                .onFocusChanged { popupFocused.set(it.isFocused) }
                                .focusable(),
                        )
                        LaunchedEffect(Unit) { requester.requestFocus() }
                    }
                }
            },
        ) {
            window.focus()
            awaitUntil("window focused") { window.isFocused }
            shown.value = true
            awaitUntil("popup focused") { popupFocused.get() }
            settle()

            stroke(KVK_ESCAPE)
            awaitUntil("the popup saw Escape") { escapes.get() == 1 }
            settle()
            check(shown.value) { "a consumed Escape dismissed the popup" }

            consumeEscape.set(false)
            stroke(KVK_ESCAPE)
            awaitUntil("popup dismissed", detail = { "escapes=${escapes.get()}" }) { !shown.value }
            settle()
            check(dismissals.get() == 1) { "dismissed ${dismissals.get()} times" }
        }
    }

    private suspend fun TaoWindowTestScope.stroke(
        keyCode: Int,
        modifiers: Long = 0L,
    ) {
        for (down in listOf(true, false)) {
            check(NativeMetalBridge.nativeDiagInjectKey(window.nativeHandle, keyCode, modifiers, down)) {
                "key $keyCode not queued: NUCLEUS_TAO_INPUT_INJECTION=1?"
            }
            delay(KEY_HOLD_MILLIS)
        }
    }

    private val POPUP_SIZE = 120.dp
    private const val KVK_ESCAPE = 0x35
    private const val KVK_F5 = 0x60
    private const val KEY_HOLD_MILLIS = 80L
}
