package dev.nucleusframework.mediaplayer.android

import android.graphics.Bitmap
import android.graphics.Typeface
import android.text.Layout
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import dev.nucleusframework.mediaplayer.subtitle.SubtitleBitmap
import dev.nucleusframework.mediaplayer.subtitle.SubtitleCue
import dev.nucleusframework.mediaplayer.subtitle.SubtitleLayout
import dev.nucleusframework.mediaplayer.subtitle.SubtitleSpan

/**
 * Maps Media3's cues to [SubtitleCue]s, timed 0..0: they are the cues showing now. Cues with
 * neither text nor picture are dropped.
 */
@UnstableApi
internal fun List<Cue>.toSubtitleCues(): List<SubtitleCue> = mapNotNull { it.toSubtitleCue() }

@UnstableApi
private fun Cue.toSubtitleCue(): SubtitleCue? {
    val picture = bitmap?.toSubtitleBitmap()
    val content = text
    val plain = content?.toString().orEmpty()
    if (picture == null && plain.isBlank()) return null
    return SubtitleCue(
        startTime = 0,
        endTime = 0,
        text = if (picture != null) "" else plain,
        spans = if (picture == null && content is Spanned) content.toSubtitleSpans() else emptyList(),
        layout = toSubtitleLayout(),
        bitmap = picture,
    )
}

@UnstableApi
private fun Cue.toSubtitleLayout(): SubtitleLayout =
    SubtitleLayout(
        line = line.orUnset(),
        lineType =
            if (lineType ==
                Cue.LINE_TYPE_NUMBER
            ) {
                SubtitleLayout.LineType.NUMBER
            } else {
                SubtitleLayout.LineType.FRACTION
            },
        lineAnchor = lineAnchor.toAnchor(SubtitleLayout.Anchor.START),
        position = position.orUnset(),
        positionAnchor = positionAnchor.toAnchor(SubtitleLayout.Anchor.MIDDLE),
        size = size.orUnset(),
        bitmapHeight = bitmapHeight.orUnset(),
        textAlignment =
            when (textAlignment) {
                Layout.Alignment.ALIGN_NORMAL -> SubtitleLayout.TextAlignment.START
                Layout.Alignment.ALIGN_OPPOSITE -> SubtitleLayout.TextAlignment.END
                else -> SubtitleLayout.TextAlignment.CENTER
            },
        windowColor = if (windowColorSet) windowColor else null,
    )

private fun Float.orUnset(): Float = if (this == Cue.DIMEN_UNSET) SubtitleLayout.UNSET else this

private fun Int.toAnchor(default: SubtitleLayout.Anchor): SubtitleLayout.Anchor =
    when (this) {
        Cue.ANCHOR_TYPE_START -> SubtitleLayout.Anchor.START
        Cue.ANCHOR_TYPE_MIDDLE -> SubtitleLayout.Anchor.MIDDLE
        Cue.ANCHOR_TYPE_END -> SubtitleLayout.Anchor.END
        else -> default
    }

/** One [SubtitleSpan] per supported Android span; overlapping spans are kept as they are. */
private fun Spanned.toSubtitleSpans(): List<SubtitleSpan> =
    getSpans(0, length, Any::class.java).mapNotNull { span ->
        val start = getSpanStart(span)
        val end = getSpanEnd(span)
        if (start < 0 || end <= start) return@mapNotNull null
        val base = SubtitleSpan(start, end)
        when (span) {
            is StyleSpan ->
                when (span.style) {
                    Typeface.BOLD -> base.copy(bold = true)
                    Typeface.ITALIC -> base.copy(italic = true)
                    Typeface.BOLD_ITALIC -> base.copy(bold = true, italic = true)
                    else -> null
                }
            is UnderlineSpan -> base.copy(underline = true)
            is StrikethroughSpan -> base.copy(strikethrough = true)
            is ForegroundColorSpan -> base.copy(color = span.foregroundColor)
            is BackgroundColorSpan -> base.copy(backgroundColor = span.backgroundColor)
            is RelativeSizeSpan -> base.copy(relativeSize = span.sizeChange)
            is TypefaceSpan -> span.family?.let { base.copy(fontFamily = it) }
            else -> null
        }
    }

private fun Bitmap.toSubtitleBitmap(): SubtitleBitmap? {
    if (width <= 0 || height <= 0) return null
    val pixels = IntArray(width * height)
    // getPixels returns non-premultiplied ARGB whatever the bitmap's config.
    getPixels(pixels, 0, width, 0, 0, width, height)
    return SubtitleBitmap(width, height, pixels)
}
