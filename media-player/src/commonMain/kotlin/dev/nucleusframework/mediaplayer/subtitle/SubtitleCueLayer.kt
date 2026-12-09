package dev.nucleusframework.mediaplayer.subtitle

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import kotlin.math.roundToInt

/**
 * Draws [cues] over the video: the cues with no layout stacked at the bottom centre as one
 * block (as plain SRT always was), each positioned cue and each image cue where its
 * [SubtitleLayout] puts it, in the video's frame. The frame is the video fitted in this box at
 * [videoAspectRatio] (the whole box when it is not known).
 */
@Composable
internal fun SubtitleCueLayer(
    cues: List<SubtitleCue>,
    videoAspectRatio: Float,
    textStyle: TextStyle,
    backgroundColor: Color,
    modifier: Modifier = Modifier,
) {
    if (cues.isEmpty()) return
    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val boxWidth = constraints.maxWidth.toFloat()
        val boxHeight = constraints.maxHeight.toFloat()
        val (frameWidth, frameHeight) = fitFrame(boxWidth, boxHeight, videoAspectRatio)
        val density = androidx.compose.ui.platform.LocalDensity.current
        Box(
            Modifier.size(with(density) { frameWidth.toDp() }, with(density) { frameHeight.toDp() }),
        ) {
            val (plain, positioned) = cues.partition { it.bitmap == null && it.layout == SubtitleLayout.Default }
            if (plain.isNotEmpty()) {
                Box(Modifier.fillMaxSize().padding(bottom = BOTTOM_MARGIN), contentAlignment = Alignment.BottomCenter) {
                    CueText(joinCues(plain), textStyle, TextAlign.Center, backgroundColor)
                }
            }
            for (cue in positioned) PositionedCue(cue, textStyle, backgroundColor)
        }
    }
}

/** Width and height of a video of [aspectRatio] fitted in a box. */
private fun fitFrame(
    width: Float,
    height: Float,
    aspectRatio: Float,
): Pair<Float, Float> {
    if (aspectRatio <= 0f || width <= 0f || height <= 0f) return width to height
    return if (width / height > aspectRatio) height * aspectRatio to height else width to width / aspectRatio
}

@Composable
private fun PositionedCue(
    cue: SubtitleCue,
    textStyle: TextStyle,
    backgroundColor: Color,
) {
    val layout = cue.layout
    val lineHeightPx =
        with(androidx.compose.ui.platform.LocalDensity.current) {
            val size = if (textStyle.fontSize.isSpecified) textStyle.fontSize else DEFAULT_FONT_SIZE
            size.toPx() * LINE_HEIGHT_FACTOR
        }
    Layout(
        content = {
            val bitmap = cue.bitmap
            if (bitmap != null) {
                val image = remember(bitmap) { bitmap.toImageBitmap() }
                Image(image, contentDescription = null, contentScale = ContentScale.FillBounds)
            } else {
                val alignment =
                    when (layout.textAlignment) {
                        SubtitleLayout.TextAlignment.START -> TextAlign.Start
                        SubtitleLayout.TextAlignment.CENTER -> TextAlign.Center
                        SubtitleLayout.TextAlignment.END -> TextAlign.End
                    }
                val box = layout.windowColor?.let { Color(it) } ?: backgroundColor
                CueText(cue.toAnnotatedString(), textStyle, alignment, box)
            }
        },
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val bitmap = cue.bitmap
        val boxWidth =
            when {
                layout.size != SubtitleLayout.UNSET -> (layout.size * width).roundToInt()
                bitmap != null -> bitmap.width.coerceAtMost(width)
                else -> (width * DEFAULT_WIDTH_FRACTION).roundToInt()
            }.coerceIn(1, width)
        val childConstraints =
            if (bitmap != null) {
                val bitmapHeight =
                    if (layout.bitmapHeight != SubtitleLayout.UNSET) {
                        (layout.bitmapHeight * height).roundToInt()
                    } else {
                        (boxWidth.toFloat() * bitmap.height / bitmap.width).roundToInt()
                    }
                Constraints.fixed(boxWidth, bitmapHeight.coerceIn(1, height))
            } else {
                Constraints(maxWidth = boxWidth, maxHeight = height)
            }
        val placeable = measurables.single().measure(childConstraints)
        val anchorX = if (layout.position == SubtitleLayout.UNSET) width / 2f else layout.position * width
        val x =
            anchored(
                anchorX,
                placeable.width,
                if (layout.position ==
                    SubtitleLayout.UNSET
                ) {
                    SubtitleLayout.Anchor.MIDDLE
                } else {
                    layout.positionAnchor
                },
            )
        val y =
            when {
                layout.line == SubtitleLayout.UNSET ->
                    height - placeable.height - BOTTOM_MARGIN.roundToPx()
                layout.lineType == SubtitleLayout.LineType.FRACTION ->
                    anchored(layout.line * height, placeable.height, layout.lineAnchor)
                layout.line >= 0 -> (layout.line * lineHeightPx).roundToInt()
                else ->
                    (height + layout.line * lineHeightPx).roundToInt() - placeable.height +
                        lineHeightPx.roundToInt()
            }
        layout(width, height) {
            placeable.place(
                x.coerceIn(0, (width - placeable.width).coerceAtLeast(0)),
                y.coerceIn(0, (height - placeable.height).coerceAtLeast(0)),
            )
        }
    }
}

private fun anchored(
    at: Float,
    extent: Int,
    anchor: SubtitleLayout.Anchor,
): Int =
    when (anchor) {
        SubtitleLayout.Anchor.START -> at
        SubtitleLayout.Anchor.MIDDLE -> at - extent / 2f
        SubtitleLayout.Anchor.END -> at - extent
    }.roundToInt()

@Composable
private fun CueText(
    text: AnnotatedString,
    textStyle: TextStyle,
    alignment: TextAlign,
    backgroundColor: Color,
) {
    BasicText(
        text = text,
        style = textStyle.copy(textAlign = alignment),
        modifier =
            Modifier
                .background(backgroundColor, shape = RoundedCornerShape(4.dp))
                .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

/** The text cues with no layout joined line after line, each keeping its spans. */
private fun joinCues(cues: List<SubtitleCue>): AnnotatedString =
    buildAnnotatedString {
        cues.forEachIndexed { index, cue ->
            if (index > 0) append('\n')
            append(cue.toAnnotatedString())
        }
    }

/** The cue's text with its [SubtitleSpan]s as Compose span styles. */
internal fun SubtitleCue.toAnnotatedString(): AnnotatedString =
    buildAnnotatedString {
        append(text)
        for (span in spans) {
            val start = span.start.coerceIn(0, text.length)
            val end = span.end.coerceIn(start, text.length)
            if (start == end) continue
            addStyle(span.toSpanStyle(), start, end)
        }
    }

private fun SubtitleSpan.toSpanStyle(): SpanStyle {
    val decorations =
        listOfNotNull(
            TextDecoration.Underline.takeIf { underline },
            TextDecoration.LineThrough.takeIf { strikethrough },
        )
    return SpanStyle(
        color = color?.let { Color(it) } ?: Color.Unspecified,
        fontWeight = if (bold) FontWeight.Bold else null,
        fontStyle = if (italic) FontStyle.Italic else null,
        background = backgroundColor?.let { Color(it) } ?: Color.Unspecified,
        textDecoration = if (decorations.isEmpty()) null else TextDecoration.combine(decorations),
        fontSize = relativeSize?.let { TextUnit(it, androidx.compose.ui.unit.TextUnitType.Em) } ?: TextUnit.Unspecified,
    )
}

/** The cue picture as an image Compose can draw. */
internal expect fun SubtitleBitmap.toImageBitmap(): ImageBitmap

private val BOTTOM_MARGIN = 24.dp
private const val DEFAULT_FONT_SIZE_SP = 18f
private val DEFAULT_FONT_SIZE = TextUnit(DEFAULT_FONT_SIZE_SP, androidx.compose.ui.unit.TextUnitType.Sp)
private const val LINE_HEIGHT_FACTOR = 1.2f
private const val DEFAULT_WIDTH_FRACTION = 0.8f
