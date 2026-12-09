package dev.nucleusframework.pdf

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Clickable regions over the page's links. Each link is an invisible [Box] positioned at
 * the link rect (PDF points → container px), with a hand cursor on desktop and click
 * semantics for accessibility. Using `clickable` (instead of raw pointer handling) keeps
 * the scroll interplay correct: a touch scroll started on a link still scrolls the list.
 */
@Composable
internal fun LinkLayer(
    links: PageLinks,
    onLinkClick: ((PdfLink) -> Boolean)?,
    modifier: Modifier = Modifier,
) {
    val uriHandler = LocalUriHandler.current
    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val containerW = with(density) { maxWidth.roundToPx() }.toFloat()
        val containerH = with(density) { maxHeight.roundToPx() }.toFloat()
        val pageW = links.pageSize.widthPoints
        val pageH = links.pageSize.heightPoints
        if (pageW <= 0f || pageH <= 0f || containerW <= 0f || containerH <= 0f) return@BoxWithConstraints
        val scaleX = containerW / pageW
        val scaleY = containerH / pageH

        for (link in links.links) {
            val leftPx = link.left * scaleX
            val topPx = containerH - link.top * scaleY
            val widthPx = (link.right - link.left) * scaleX
            val heightPx = (link.top - link.bottom) * scaleY
            if (widthPx <= 0f || heightPx <= 0f) continue
            Box(
                Modifier
                    .offset { IntOffset(leftPx.roundToInt(), topPx.roundToInt()) }
                    .size(
                        width = with(density) { widthPx.toDp() },
                        height = with(density) { heightPx.toDp() },
                    ).pointerHoverIcon(PointerIcon.Hand)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClickLabel = link.uri,
                    ) {
                        if (onLinkClick?.invoke(link) != true) {
                            link.uri?.let { uri -> runCatching { uriHandler.openUri(uri) } }
                        }
                    },
            )
        }
    }
}

/** The matches of [PdfReaderState.search] on one page, the current one stronger. */
@Composable
internal fun SearchHighlightLayer(
    matches: List<PdfSearchMatch>,
    current: PdfSearchMatch?,
    pageSize: PageSize,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) {
        if (pageSize.widthPoints <= 0f || pageSize.heightPoints <= 0f) return@Canvas
        val map = PageMapping(pageSize.widthPoints, pageSize.heightPoints, size.width, size.height)
        for (match in matches) {
            val color = if (match == current) CURRENT_MATCH else MATCH
            for (rect in match.rects) {
                drawRect(color, Offset(map.left(rect), map.top(rect)), Size(map.width(rect), map.height(rect)))
            }
        }
    }
}

/**
 * The page's form fields, filled in place: a press on a widget goes to PDFium as mouse
 * events (it toggles check boxes, opens combo boxes, places the caret), and while a field of
 * this page has the focus the keyboard goes to it ([PdfReaderState.formEvent]). Copy of the
 * field's selection on Ctrl/Cmd+C; Ctrl/Cmd+A, Z, Y (or Shift+Z) select all, undo and redo.
 * A press outside every widget of the page takes the focus away. Touch keyboards are not
 * raised: on a phone, fill fields with [PdfDocument.setFormFieldText] from a text field of
 * the app's own.
 */
@Composable
internal fun FormLayer(
    state: PdfReaderState,
    pageIndex: Int,
    widgets: List<PdfAnnotation>,
    pageSize: PageSize,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    val clipboard = LocalClipboard.current
    val uriHandler = LocalUriHandler.current
    val focused = state.focusedFormField?.first == pageIndex
    // The focused field's selection, for copy: kept across recompositions.
    val selected = remember { arrayOfNulls<String>(1) }

    // One queue, drained in order: a coroutine per event would let a release reach PDFium
    // before its press (and toggle the field that had the focus instead).
    val events = remember { Channel<PdfFormEvent>(Channel.UNLIMITED) }
    LaunchedEffect(events, pageIndex) {
        for (event in events) {
            val result = state.formEvent(pageIndex, event) ?: continue
            selected[0] = result.selectedText
            result.uris.forEach { uri -> runCatching { uriHandler.openUri(uri) } }
        }
    }

    fun send(event: PdfFormEvent) {
        events.trySend(event)
    }

    LaunchedEffect(focused) { if (focused) runCatching { focusRequester.requestFocus() } }

    BoxWithConstraints(
        modifier
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                focused &&
                    handleKey(event, ::send) {
                        selected[0]?.takeIf { it.isNotEmpty() }?.let { text ->
                            scope.launch { clipboard.setClipEntry(textClipEntry(text)) }
                        }
                    }
            }.then(if (focused) Modifier.pointerInput(pageIndex) { killFocusOnPress(::send) } else Modifier),
    ) {
        val density = LocalDensity.current
        val w = with(density) { maxWidth.toPx() }
        val h = with(density) { maxHeight.toPx() }
        if (pageSize.widthPoints <= 0f || pageSize.heightPoints <= 0f || w <= 0f || h <= 0f) return@BoxWithConstraints
        val map = PageMapping(pageSize.widthPoints, pageSize.heightPoints, w, h)
        for (widget in widgets) {
            if (widget.formField?.isReadOnly == false) {
                FormWidget(widget, map) { event ->
                    runCatching { focusRequester.requestFocus() }
                    send(event)
                }
            }
        }
    }
}

/**
 * While a field of the page is edited, a press outside its widgets (they consume theirs) ends
 * the editing. Only then: a layer over the whole page would take the presses of the links and
 * the text under it. The press is not consumed, so the list still scrolls.
 */
private suspend fun PointerInputScope.killFocusOnPress(send: (PdfFormEvent) -> Unit) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = true)
        send(PdfFormEvent.KillFocus())
    }
}

/**
 * One widget's press target: a press and its release go to PDFium where they happened. The
 * gesture is keyed on where the widget is, not on the widget: the page is read again after the
 * press (its value changed), and a restart there would lose the release.
 */
@Composable
private fun FormWidget(
    widget: PdfAnnotation,
    map: PageMapping,
    send: (PdfFormEvent) -> Unit,
) {
    val density = LocalDensity.current
    val left = map.left(widget.rect)
    val top = map.top(widget.rect)
    val icon = if (widget.formField?.type == PdfFormFieldType.TEXT_FIELD) PointerIcon.Text else PointerIcon.Hand
    val currentSend by rememberUpdatedState(send)
    Box(
        Modifier
            .offset { IntOffset(left.roundToInt(), top.roundToInt()) }
            .size(
                with(density) { map.width(widget.rect).toDp() },
                with(density) { map.height(widget.rect).toDp() },
            ).pointerHoverIcon(icon)
            .pointerInput(widget.index, widget.rect, map) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    val x = map.toPageX(left + down.position.x)
                    val y = map.toPageY(top + down.position.y)
                    currentSend(PdfFormEvent.MouseDown(x, y))
                    waitForUpOrCancellation()?.consume()
                    currentSend(PdfFormEvent.MouseUp(x, y))
                }
            },
    )
}

/** Ctrl/Cmd shortcuts: select all, undo, redo, copy. */
private fun commandKey(
    event: KeyEvent,
    send: (PdfFormEvent) -> Unit,
    copy: () -> Unit,
): Boolean {
    when (event.key) {
        Key.A -> send(PdfFormEvent.SelectAll())
        Key.Z -> send(if (event.isShiftPressed) PdfFormEvent.Redo() else PdfFormEvent.Undo())
        Key.Y -> send(PdfFormEvent.Redo())
        Key.C -> copy()
        else -> return false
    }
    return true
}

private fun handleKey(
    event: KeyEvent,
    send: (PdfFormEvent) -> Unit,
    copy: () -> Unit,
): Boolean {
    val mods =
        (if (event.isShiftPressed) MOD_SHIFT else 0) or
            (if (event.isCtrlPressed) MOD_CONTROL else 0) or
            (if (event.isAltPressed) MOD_ALT else 0) or
            (if (event.isMetaPressed) MOD_META else 0)
    if (event.type == KeyEventType.KeyDown && (event.isCtrlPressed || event.isMetaPressed)) {
        return commandKey(event, send, copy)
    }
    val vk = VIRTUAL_KEYS[event.key]
    when (event.type) {
        KeyEventType.KeyDown -> {
            if (vk != null) send(PdfFormEvent.KeyDown(vk, mods))
            val ch = event.utf16CodePoint
            // Characters only: control keys arrive as KeyDown above (PDFium wants both for Enter).
            if (ch >= PRINTABLE && ch != DELETE_CHAR) send(PdfFormEvent.Char(ch, mods))
            return vk != null || ch >= PRINTABLE
        }
        KeyEventType.KeyUp -> {
            if (vk != null) send(PdfFormEvent.KeyUp(vk, mods))
            return vk != null
        }
        else -> return false
    }
}

private val MATCH = Color(MATCH_ARGB)
private val CURRENT_MATCH = Color(CURRENT_MATCH_ARGB)
private const val MATCH_ARGB = 0x66FFEB3B
private const val CURRENT_MATCH_ARGB = 0x99FF9800

private const val MOD_SHIFT = 1
private const val MOD_CONTROL = 2
private const val MOD_ALT = 4
private const val MOD_META = 8
private const val PRINTABLE = 0x20
private const val DELETE_CHAR = 0x7F

/** Compose keys to the Windows virtual-key codes PDFium's form layer reads (`FWL_VKEY_*`). */
@Suppress("MagicNumber") // The FWL_VKEY_* values.
private val VIRTUAL_KEYS: Map<Key, Int> =
    mapOf(
        Key.Backspace to 0x08,
        Key.Tab to 0x09,
        Key.Enter to 0x0D,
        Key.NumPadEnter to 0x0D,
        Key.Escape to 0x1B,
        Key.PageUp to 0x21,
        Key.PageDown to 0x22,
        Key.MoveEnd to 0x23,
        Key.MoveHome to 0x24,
        Key.DirectionLeft to 0x25,
        Key.DirectionUp to 0x26,
        Key.DirectionRight to 0x27,
        Key.DirectionDown to 0x28,
        Key.Delete to 0x2E,
    )
