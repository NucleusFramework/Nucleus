@file:OptIn(ExperimentalForeignApi::class)

package dev.nucleusframework.mediaplayer.ios

import dev.nucleusframework.mediaplayer.subtitle.SubtitleCue
import dev.nucleusframework.mediaplayer.subtitle.SubtitleLayout
import dev.nucleusframework.mediaplayer.subtitle.SubtitleSpan
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.CoreFoundation.CFRetain
import platform.CoreFoundation.CFStringRef
import platform.CoreMedia.kCMTextMarkupAlignmentType_End
import platform.CoreMedia.kCMTextMarkupAlignmentType_Left
import platform.CoreMedia.kCMTextMarkupAlignmentType_Right
import platform.CoreMedia.kCMTextMarkupAlignmentType_Start
import platform.CoreMedia.kCMTextMarkupAttribute_Alignment
import platform.CoreMedia.kCMTextMarkupAttribute_BackgroundColorARGB
import platform.CoreMedia.kCMTextMarkupAttribute_BoldStyle
import platform.CoreMedia.kCMTextMarkupAttribute_CharacterBackgroundColorARGB
import platform.CoreMedia.kCMTextMarkupAttribute_FontFamilyName
import platform.CoreMedia.kCMTextMarkupAttribute_ForegroundColorARGB
import platform.CoreMedia.kCMTextMarkupAttribute_ItalicStyle
import platform.CoreMedia.kCMTextMarkupAttribute_OrthogonalLinePositionPercentageRelativeToWritingDirection
import platform.CoreMedia.kCMTextMarkupAttribute_RelativeFontSize
import platform.CoreMedia.kCMTextMarkupAttribute_TextPositionPercentageRelativeToWritingDirection
import platform.CoreMedia.kCMTextMarkupAttribute_UnderlineStyle
import platform.CoreMedia.kCMTextMarkupAttribute_WritingDirectionSizePercentage
import platform.Foundation.CFBridgingRelease
import platform.Foundation.NSAttributedString
import platform.Foundation.NSMakeRange
import platform.Foundation.NSNumber
import platform.Foundation.enumerateAttributesInRange
import kotlin.math.roundToInt

/**
 * A legible output's cue with its CMTextMarkup styles and placement, or null when it shows no
 * text. Offsets are UTF-16, as in the attributed string; the cue is trimmed like a plain one.
 */
internal fun NSAttributedString.toSubtitleCue(): SubtitleCue? {
    val raw = string
    val start = raw.indexOfFirst { !it.isWhitespace() }
    if (start < 0) return null
    val end = raw.indexOfLast { !it.isWhitespace() } + 1
    val text = raw.substring(start, end)

    var line: Any? = null
    var position: Any? = null
    var width: Any? = null
    var align: Any? = null
    var window: Any? = null
    val spans = mutableListOf<SubtitleSpan>()
    enumerateAttributesInRange(NSMakeRange(0u, raw.length.toULong()), 0u) { attrs, range, _ ->
        if (attrs == null) return@enumerateAttributesInRange
        // Placement applies to the whole cue: the first range that sets it wins.
        line = line ?: attrs[Markup.line]
        position = position ?: attrs[Markup.position]
        width = width ?: attrs[Markup.width]
        align = align ?: attrs[Markup.alignment]
        window = window ?: attrs[Markup.background]
        val (from, to) = range.useContents { location.toInt() to (location + length).toInt() }
        val spanStart = maxOf(from, start) - start
        val spanEnd = minOf(to, end) - start
        if (spanEnd <= spanStart) return@enumerateAttributesInRange
        val span =
            SubtitleSpan(
                start = spanStart,
                end = spanEnd,
                bold = flag(attrs[Markup.bold]),
                italic = flag(attrs[Markup.italic]),
                underline = flag(attrs[Markup.underline]),
                color = argb(attrs[Markup.foreground]),
                backgroundColor = argb(attrs[Markup.characterBackground]),
                relativeSize = relativeSize(attrs[Markup.relativeSize]),
                fontFamily = attrs[Markup.fontFamily] as? String,
            )
        if (span != SubtitleSpan(spanStart, spanEnd)) spans += span
    }
    val layout =
        SubtitleLayout(
            line = fraction(line),
            position = fraction(position),
            size = fraction(width),
            textAlignment =
                when (align as? String) {
                    Markup.alignStart, Markup.alignLeft -> SubtitleLayout.TextAlignment.START
                    Markup.alignEnd, Markup.alignRight -> SubtitleLayout.TextAlignment.END
                    else -> SubtitleLayout.TextAlignment.CENTER
                },
            windowColor = argb(window),
        )
    return SubtitleCue(0, 0, text, spans, layout)
}

/** The CMTextMarkup keys and values as Kotlin strings, the attributed string's dictionary keys. */
private object Markup {
    val foreground = key(kCMTextMarkupAttribute_ForegroundColorARGB)
    val background = key(kCMTextMarkupAttribute_BackgroundColorARGB)
    val characterBackground = key(kCMTextMarkupAttribute_CharacterBackgroundColorARGB)
    val bold = key(kCMTextMarkupAttribute_BoldStyle)
    val italic = key(kCMTextMarkupAttribute_ItalicStyle)
    val underline = key(kCMTextMarkupAttribute_UnderlineStyle)
    val relativeSize = key(kCMTextMarkupAttribute_RelativeFontSize)
    val fontFamily = key(kCMTextMarkupAttribute_FontFamilyName)
    val line = key(kCMTextMarkupAttribute_OrthogonalLinePositionPercentageRelativeToWritingDirection)
    val position = key(kCMTextMarkupAttribute_TextPositionPercentageRelativeToWritingDirection)
    val width = key(kCMTextMarkupAttribute_WritingDirectionSizePercentage)
    val alignment = key(kCMTextMarkupAttribute_Alignment)
    val alignStart = key(kCMTextMarkupAlignmentType_Start)
    val alignEnd = key(kCMTextMarkupAlignmentType_End)
    val alignLeft = key(kCMTextMarkupAlignmentType_Left)
    val alignRight = key(kCMTextMarkupAlignmentType_Right)

    // The constants are not owned: retain before CFBridgingRelease hands one reference to ARC.
    private fun key(ref: CFStringRef?): String? = ref?.let { CFBridgingRelease(CFRetain(it)) as? String }
}

private fun number(value: Any?): Double? =
    when (value) {
        is NSNumber -> value.doubleValue
        is Number -> value.toDouble()
        else -> null
    }

private fun flag(value: Any?): Boolean =
    when (value) {
        is Boolean -> value
        is NSNumber -> value.boolValue
        else -> false
    }

/** A relative font size (percent) as a factor; 100 % is the player's own size, left unset. */
private fun relativeSize(value: Any?): Float? =
    number(value)?.takeIf { it > 0 && it != PERCENT }?.let { (it / PERCENT).toFloat() }

/** A percentage attribute as a fraction, or [SubtitleLayout.UNSET]. */
private fun fraction(value: Any?): Float = number(value)?.let { (it / PERCENT).toFloat() } ?: SubtitleLayout.UNSET

private const val PERCENT = 100.0
private const val CHANNEL_MAX = 255
private const val CHANNEL_BITS = 8
private const val ARGB_COMPONENTS = 4

/** A CMTextMarkup colour (A, R, G, B in 0..1) as ARGB. */
private fun argb(value: Any?): Int? {
    val components = (value as? List<*>)?.takeIf { it.size == ARGB_COMPONENTS } ?: return null
    var argb = 0
    for (c in components) {
        val v = number(c) ?: return null
        argb = (argb shl CHANNEL_BITS) or (v.coerceIn(0.0, 1.0) * CHANNEL_MAX).roundToInt()
    }
    return argb
}
