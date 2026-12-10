package dev.nucleusframework.mediaplayer

import androidx.compose.runtime.Immutable

/**
 * A chapter of the media ([MediaPlaybackState.chapters]): a named span of its timeline.
 *
 * @param title the chapter's name in the media's first language, when it has one.
 * @param startMs where it starts, in milliseconds.
 * @param endMs where it ends, in milliseconds: the next chapter's start, or the duration for the
 *   last one when the media does not say.
 */
@Immutable
public data class MediaChapter(
    val title: String?,
    val startMs: Long,
    val endMs: Long,
)
