package dev.nucleusframework.mediaplayer.subtitle

import androidx.compose.runtime.Immutable

/**
 * A subtitle cue: what to show between [startTime] and [endTime].
 *
 * A text cue has [text], optionally styled by [spans]; an image cue (PGS) has [bitmap] and an
 * empty [text]. [layout] places either inside the video; [SubtitleLayout.Default] keeps the cue
 * at the bottom centre, as plain SRT does.
 *
 * @property startTime The start time of the subtitle in milliseconds
 * @property endTime The end time of the subtitle in milliseconds
 * @property text The text content of the subtitle, without markup
 * @property spans Styles applied to ranges of [text]
 * @property layout Where the cue sits in the video
 * @property bitmap The picture of an image cue, or null for a text cue
 */
@Immutable
public data class SubtitleCue(
    val startTime: Long,
    val endTime: Long,
    val text: String,
    val spans: List<SubtitleSpan> = emptyList(),
    val layout: SubtitleLayout = SubtitleLayout.Default,
    val bitmap: SubtitleBitmap? = null,
) {
    /** Kept for binary compatibility with the plain text cue of earlier releases. */
    public constructor(startTime: Long, endTime: Long, text: String) :
        this(startTime, endTime, text, emptyList(), SubtitleLayout.Default, null)

    /**
     * Checks if this subtitle cue should be displayed at the given time.
     *
     * @param currentTimeMs The current playback time in milliseconds
     * @return True if the cue should be displayed, false otherwise
     */
    public fun isActive(currentTimeMs: Long): Boolean = currentTimeMs in startTime..endTime
}

/**
 * A style over `text[start until end]` of a [SubtitleCue]. A null or false field leaves the
 * subtitle style of the player in force.
 *
 * @property start First character of the range
 * @property end End of the range (exclusive)
 * @property color Text colour as ARGB
 * @property backgroundColor Background colour of the range as ARGB
 * @property relativeSize Font size as a factor of the player's subtitle size
 * @property fontFamily Font family name asked for by the subtitle file
 */
@Immutable
public data class SubtitleSpan(
    val start: Int,
    val end: Int,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strikethrough: Boolean = false,
    val color: Int? = null,
    val backgroundColor: Int? = null,
    val relativeSize: Float? = null,
    val fontFamily: String? = null,
)

/**
 * Where a cue sits in the video, in the model of WebVTT and Media3's `Cue`: fractions of the
 * video's width and height, [UNSET] when the subtitle file leaves the choice to the player.
 *
 * @property line Vertical position: a fraction of the height when [lineType] is
 *   [LineType.FRACTION], a line number (negative from the bottom) when [LineType.NUMBER]
 * @property lineAnchor Which edge of the cue box [line] places
 * @property position Horizontal position as a fraction of the width
 * @property positionAnchor Which edge of the cue box [position] places
 * @property size Width of the cue box as a fraction of the width
 * @property bitmapHeight Height of an image cue as a fraction of the height
 * @property textAlignment Alignment of the lines inside the cue box
 * @property windowColor Colour of the whole cue box as ARGB, when the format sets one
 */
@Immutable
public data class SubtitleLayout(
    val line: Float = UNSET,
    val lineType: LineType = LineType.FRACTION,
    val lineAnchor: Anchor = Anchor.START,
    val position: Float = UNSET,
    val positionAnchor: Anchor = Anchor.MIDDLE,
    val size: Float = UNSET,
    val bitmapHeight: Float = UNSET,
    val textAlignment: TextAlignment = TextAlignment.CENTER,
    val windowColor: Int? = null,
) {
    /** How [line] is read. */
    public enum class LineType {
        /** A fraction of the video height. */
        FRACTION,

        /** A line number: from the top when positive, from the bottom when negative. */
        NUMBER,
    }

    /** Which edge of the cue box a position places. */
    public enum class Anchor {
        /** The top or left edge. */
        START,

        /** The centre. */
        MIDDLE,

        /** The bottom or right edge. */
        END,
    }

    /** Alignment of the lines of text in the cue box. */
    public enum class TextAlignment {
        /** Lines start on the left. */
        START,

        /** Lines are centred. */
        CENTER,

        /** Lines end on the right. */
        END,
    }

    /** Constants of the layout. */
    public companion object {
        /** A value the subtitle file does not set. */
        public const val UNSET: Float = -Float.MAX_VALUE

        /** Bottom centre, the placement of a cue with no layout. */
        public val Default: SubtitleLayout = SubtitleLayout()
    }
}

/**
 * The picture of an image cue, such as a PGS (Blu-ray) subtitle.
 *
 * @property width Width in pixels
 * @property height Height in pixels
 * @property pixels `width * height` ARGB pixels, row by row
 */
@Immutable
public class SubtitleBitmap(
    public val width: Int,
    public val height: Int,
    public val pixels: IntArray,
) {
    init {
        require(width > 0 && height > 0 && pixels.size == width * height) { "Bitmap size mismatch" }
    }
}

/**
 * Represents a collection of subtitle cues for a specific track.
 *
 * @property cues The list of subtitle cues
 */
@Immutable
public data class SubtitleCueList(
    val cues: List<SubtitleCue> = emptyList(),
) {
    /**
     * Gets the active subtitle cues at the given time.
     *
     * @param currentTimeMs The current playback time in milliseconds
     * @return The list of active subtitle cues
     */
    public fun getActiveCues(currentTimeMs: Long): List<SubtitleCue> = cues.filter { it.isActive(currentTimeMs) }
}
