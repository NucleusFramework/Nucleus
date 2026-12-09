package dev.nucleusframework.youtube

/** Where a [YouTubePlayerState]'s video stands, as the YouTube IFrame Player reports it. */
public enum class YouTubePlaybackState {
    /** No video yet, or one loaded but not started. */
    UNSTARTED,

    /** The video played to its end (and [YouTubePlayerState.loop] is off). */
    ENDED,

    /** The video plays. */
    PLAYING,

    /** The video is paused. */
    PAUSED,

    /** The player waits for data. */
    BUFFERING,

    /** The video is loaded and shows its thumbnail, ready to play ([YouTubePlayerState.load] without autoplay). */
    CUED,
    ;

    internal companion object {
        /** The IFrame API's `YT.PlayerState` value. */
        fun fromCode(code: Int): YouTubePlaybackState =
            when (code) {
                0 -> ENDED
                1 -> PLAYING
                2 -> PAUSED
                BUFFERING_CODE -> BUFFERING
                CUED_CODE -> CUED
                else -> UNSTARTED
            }

        private const val BUFFERING_CODE = 3
        private const val CUED_CODE = 5
    }
}

/** Why a [YouTubePlayerState] cannot play its video. */
public enum class YouTubePlayerError {
    /** The video id is malformed (IFrame API error 2). */
    INVALID_VIDEO_ID,

    /** The HTML5 player cannot play the video (error 5). */
    HTML5_PLAYER,

    /** The video does not exist or is private (error 100). */
    NOT_FOUND,

    /** The video's owner does not allow it to be embedded (errors 101 and 150). */
    NOT_EMBEDDABLE,

    /**
     * YouTube refused the player for its missing identity (error 153): the page's origin is not an
     * http(s) URL. Set [YouTubePlayerOptions.origin].
     */
    MISSING_REFERRER,

    /** The IFrame Player API could not be loaded (no network, blocked host). */
    API_UNAVAILABLE,

    /** Any other error the player reports. */
    UNKNOWN,
    ;

    internal companion object {
        /** The IFrame API's `onError` code; `-1` is the page's own "API script failed to load". */
        fun fromCode(code: Int): YouTubePlayerError =
            when (code) {
                2 -> INVALID_VIDEO_ID
                HTML5_CODE -> HTML5_PLAYER
                NOT_FOUND_CODE -> NOT_FOUND
                NOT_EMBEDDABLE_CODE, NOT_EMBEDDABLE_ALIAS_CODE -> NOT_EMBEDDABLE
                MISSING_REFERRER_CODE -> MISSING_REFERRER
                -1 -> API_UNAVAILABLE
                else -> UNKNOWN
            }

        private const val HTML5_CODE = 5
        private const val NOT_FOUND_CODE = 100
        private const val NOT_EMBEDDABLE_CODE = 101

        /** Same as 101, "disguised" by YouTube. */
        private const val NOT_EMBEDDABLE_ALIAS_CODE = 150
        private const val MISSING_REFERRER_CODE = 153
    }
}
