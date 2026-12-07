package dev.nucleusframework.mediaplayer

import androidx.compose.runtime.Immutable

private const val FULL_PERCENTAGE = 100.0

/**
 * A contiguous span of media that has already been buffered (downloaded and ready to be decoded),
 * expressed in seconds from the start of the media.
 *
 * Buffered ranges mirror the HTML5 `HTMLMediaElement.buffered` model: a player may hold several
 * disjoint ranges, for example after seeking forward into an unbuffered part of a stream.
 *
 * @property start inclusive start of the range, in seconds
 * @property end inclusive end of the range, in seconds
 */
@Immutable
public data class BufferedRange(
    val start: Double,
    val end: Double,
) {
    /** Length of the range in seconds. Never negative. */
    public val duration: Double get() = (end - start).coerceAtLeast(0.0)

    /** Returns `true` when [positionSeconds] falls inside this range. */
    public operator fun contains(positionSeconds: Double): Boolean = positionSeconds in start..end
}

/**
 * Returns the end (in seconds) of the buffered range containing [positionSeconds], i.e. how far
 * playback can continue uninterrupted from that position.
 *
 * When no range covers the position, [positionSeconds] itself is returned, meaning "nothing is
 * buffered ahead".
 */
public fun List<BufferedRange>.bufferedEndAt(positionSeconds: Double): Double =
    firstOrNull { positionSeconds in it }?.end ?: positionSeconds

/**
 * Returns the end of the span containing [positionSeconds] as a percentage of [durationSeconds].
 * In a gap the indicator ends at the playhead. An unknown duration gives zero.
 */
public fun List<BufferedRange>.bufferedPercentageAt(
    positionSeconds: Double,
    durationSeconds: Double,
): Float {
    if (!positionSeconds.isFinite() || !durationSeconds.isFinite() || durationSeconds <= 0.0) return 0f
    val end = bufferedEndAt(positionSeconds)
    return ((end / durationSeconds).coerceIn(0.0, 1.0) * FULL_PERCENTAGE).toFloat()
}

/**
 * Cleans up raw ranges coming from a platform player: drops empty or non-finite entries, clamps
 * them to `[0, durationSeconds]` when the duration is known, sorts them and merges the ones that
 * overlap or touch.
 *
 * Backends report ranges with varying degrees of tidiness, so every implementation funnels its
 * values through this function to give callers a single, predictable shape.
 */
internal fun normalizeBufferedRanges(
    ranges: List<BufferedRange>,
    durationSeconds: Double = 0.0,
): List<BufferedRange> {
    val hasDuration = durationSeconds.isFinite() && durationSeconds > 0.0

    val cleaned =
        ranges
            .asSequence()
            .filter { it.start.isFinite() && it.end.isFinite() }
            .map { range ->
                val start = range.start.coerceAtLeast(0.0)
                val end = if (hasDuration) range.end.coerceAtMost(durationSeconds) else range.end
                BufferedRange(start, end)
            }.filter { it.end > it.start }
            .sortedBy { it.start }
            .toList()

    if (cleaned.isEmpty()) return emptyList()

    val merged = ArrayList<BufferedRange>(cleaned.size)
    var current = cleaned.first()
    for (index in 1 until cleaned.size) {
        val range = cleaned[index]
        current =
            if (range.start <= current.end) {
                BufferedRange(current.start, maxOf(current.end, range.end))
            } else {
                merged.add(current)
                range
            }
    }
    merged.add(current)
    return merged
}
