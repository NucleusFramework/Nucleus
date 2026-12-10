package dev.nucleusframework.mediaplayer

/** Where a seek lands: what [MediaPlaybackState.seekMode] picks between precision and speed. */
public enum class SeekMode {
    /** The frame containing the target, decoded from the key frame before it (the default). */
    EXACT,

    /**
     * The key frame closest to the target, which shows without decoding the frames before it: the
     * fast seek of a scrubbing slider. The position moves to where the seek landed.
     */
    CLOSEST_SYNC,

    /**
     * The key frame closest to the target at once, then the frame containing the target: a
     * scrubbing slider that still ends exact. While seeks keep coming (a drag), each shows its key
     * frame and only the last one is refined; the position reads the target, as with [EXACT].
     * An engine without key-frame seeks seeks exactly once.
     */
    KEY_FRAME_THEN_EXACT,
}
