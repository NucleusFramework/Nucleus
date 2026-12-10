package dev.nucleusframework.mediaplayer.android

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.metadata.emsg.EventMessage
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.extractor.metadata.id3.UrlLinkFrame
import dev.nucleusframework.mediaplayer.AdaptiveFormat
import dev.nucleusframework.mediaplayer.AudioMode
import dev.nucleusframework.mediaplayer.BufferedRange
import dev.nucleusframework.mediaplayer.CacheConfig
import dev.nucleusframework.mediaplayer.EqualizerBand
import dev.nucleusframework.mediaplayer.ID3_SCHEME
import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import dev.nucleusframework.mediaplayer.InterruptionMode
import dev.nucleusframework.mediaplayer.MediaDownloads
import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.MediaTrack
import dev.nucleusframework.mediaplayer.PlaybackStats
import dev.nucleusframework.mediaplayer.SeekMode
import dev.nucleusframework.mediaplayer.TimedMetadata
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.VideoCache
import dev.nucleusframework.mediaplayer.VideoFrame
import dev.nucleusframework.mediaplayer.buildCachingDataSourceFactory
import dev.nucleusframework.mediaplayer.engine.BandwidthMeter
import dev.nucleusframework.mediaplayer.engine.MediaInfo
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import dev.nucleusframework.mediaplayer.engine.demuxed.codecName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import androidx.media3.common.MediaItem as ExoMediaItem

/**
 * Android: one Media3 `ExoPlayer` per session. ExoPlayer is single-threaded and `PlayerView`
 * needs it on the main looper, so every command is posted there; the position is cached by a
 * main-thread poll so the common code can read it from any thread.
 */
@UnstableApi
internal class AndroidPlaybackEngine(
    private val context: Context,
    private val audioMode: AudioMode,
    private val cacheConfig: CacheConfig,
    private val audioOnly: Boolean = false,
) : PlaybackEngine {
    override fun open(
        item: MediaItem,
        listener: SessionListener,
    ): PlaybackSession = AndroidPlaybackSession(context, audioMode, cacheConfig, item, listener, audioOnly)

    override fun assetUri(fileName: String): String = "asset:///$fileName"

    override fun clearCache() {
        if (cacheConfig.enabled) VideoCache.clear(context, cacheConfig.maxCacheSizeBytes)
    }
}

@UnstableApi
internal class AndroidPlaybackSession(
    context: Context,
    audioMode: AudioMode,
    cacheConfig: CacheConfig,
    item: MediaItem,
    private val listener: SessionListener,
    private val audioOnly: Boolean = false,
) : PlaybackSession {
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var released = false

    @Volatile private var cachedPosition = 0L

    // Loudness, equalizer and level meter, in ExoPlayer's audio chain.
    private val effects = EffectsAudioProcessor()

    // Network bytes and speed, fed by the HTTP data sources' transfers.
    private val meter = BandwidthMeter()

    // Written by the playback thread (frames) and the main thread (drops, buffer), read anywhere.
    @Volatile private var renderedFrames = 0L

    @Volatile private var droppedFrames = 0L

    @Volatile private var bufferedAheadMs = 0L

    @Volatile private var bufferedRange: BufferedRange? = null

    override val bufferedRanges: List<BufferedRange> get() = listOfNotNull(bufferedRange)

    /** A live item's seekable window (0 to its duration, in positions), refreshed with the position. */
    @Volatile private var cachedWindow: LongRange? = null

    @Volatile private var presentedMs = -1L

    @Volatile private var frameRate = 0f

    /** The previous frame handed to the surface (µs), to learn an unknown frame rate from playback. */
    private var lastPresentedUs = -1L

    /** While paused, the frame (its start, in ms) the player shows; -1 while playing. */
    private var heldFrameMs = 0L
    private var hasSurface = false
    private var ready = false
    private var buffering = false
    private var commandedPlaying = false
    private var player: ExoPlayer? = null

    /** What `VideoPlayerSurface` attaches its `PlayerView` to; null until the player exists. */
    override val videoOutput: AndroidVideoOutput = AndroidVideoOutput()

    init {
        val headers = item.headers
        onMain {
            val manageFocus = audioMode.interruptionMode == InterruptionMode.DoNotMix
            val builder =
                ExoPlayer
                    .Builder(context)
                    .setRenderersFactory(EffectsRenderersFactory(context, effects).setEnableDecoderFallback(true))
                    .setHandleAudioBecomingNoisy(manageFocus)
                    .setWakeMode(if (manageFocus) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NONE)
                    .setAudioAttributes(
                        AudioAttributes
                            .Builder()
                            .setUsage(
                                C.USAGE_MEDIA,
                            ).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                            .build(),
                        manageFocus,
                    ).setPauseAtEndOfMediaItems(false)
            // Every HTTP request of the session (the media, playlists, segments) carries the headers.
            val upstream =
                DefaultDataSource.Factory(
                    context,
                    DefaultHttpDataSource
                        .Factory()
                        .setAllowCrossProtocolRedirects(
                            true,
                        ).setDefaultRequestProperties(headers)
                        .setTransferListener(MeteringTransferListener(meter)),
                )
            // A stored URI (MediaDownloads) plays from the downloads, network or not; an app's
            // MediaDataSource is read directly, outside the cache.
            val stored = MediaDownloads.storedSourceFactory(item.uri, upstream)
            if (stored != null) {
                builder.setMediaSourceFactory(
                    DefaultMediaSourceFactory(
                        AppDataSourceFactory(stored),
                    ).setLoadErrorHandlingPolicy(NoRetryOnRefusal),
                )
            } else if (cacheConfig.enabled) {
                builder.setMediaSourceFactory(
                    DefaultMediaSourceFactory(
                        AppDataSourceFactory(
                            buildCachingDataSourceFactory(context, cacheConfig.maxCacheSizeBytes, upstream),
                        ),
                    ),
                )
            }
            // Start as soon as a little is buffered (ExoPlayer waits for 2.5 s by default), and
            // never retry a request the server refused: an HTTP 4xx is the source's error.
            builder.setLoadControl(
                DefaultLoadControl
                    .Builder()
                    .setBufferDurationsMs(MIN_BUFFER_MS, MAX_BUFFER_MS, START_BUFFER_MS, REBUFFER_MS)
                    .build(),
            )
            if (stored == null && !cacheConfig.enabled) {
                builder.setMediaSourceFactory(
                    DefaultMediaSourceFactory(
                        AppDataSourceFactory(upstream),
                    ).setLoadErrorHandlingPolicy(NoRetryOnRefusal),
                )
            }
            val p = builder.build()
            p.trackSelectionParameters =
                p.trackSelectionParameters
                    .buildUpon()
                    // The stream's default audio plays, as on every platform: not the one in the
                    // device's languages ExoPlayer would prefer.
                    .setPreferredAudioLanguages()
                    // An audio player: the video renderer is off, the picture never decoded.
                    .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, audioOnly)
                    .build()
            // The frame handed to the surface, for the paused position (see PlaybackSession.displayedFrameMs).
            p.setVideoFrameMetadataListener { presentationTimeUs, _, format, _ ->
                renderedFrames++
                presentedMs = (presentationTimeUs + US_PER_MS - 1) / US_PER_MS
                if (format.frameRate > 0f) {
                    frameRate = format.frameRate
                } else {
                    // fMP4 (HLS without FRAME-RATE, DASH) carries no frame rate: the shortest step
                    // between two frames shown tells it (a seek only ever skips more than one).
                    val delta = presentationTimeUs - lastPresentedUs
                    if (lastPresentedUs >= 0 && delta in 1..MAX_FRAME_INTERVAL_US && US_PER_S / delta > frameRate) {
                        frameRate = US_PER_S / delta
                    }
                }
                lastPresentedUs = presentationTimeUs
            }
            if (DEBUG_EVENTS) {
                p.addAnalyticsListener(
                    androidx.media3.exoplayer.util
                        .EventLogger("NucleusMedia"),
                )
            }
            p.addAnalyticsListener(
                object : AnalyticsListener {
                    override fun onDroppedVideoFrames(
                        eventTime: AnalyticsListener.EventTime,
                        droppedFrames: Int,
                        elapsedMs: Long,
                    ) {
                        this@AndroidPlaybackSession.droppedFrames += droppedFrames
                    }
                },
            )
            p.repeatMode = Player.REPEAT_MODE_OFF // looping is common code
            p.addListener(Events())
            p.setMediaItem(item.toExoMediaItem())
            p.playWhenReady = false
            p.prepare()
            player = p
            videoOutput.player = p
            pollPosition()
        }
    }

    private inner class Events : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            val p = player ?: return
            when (state) {
                Player.STATE_READY -> {
                    if (!ready) {
                        ready = true
                        listener.onReady(info(p))
                        listener.onTracks(mediaTracks(p.currentTracks, p.videoFormat))
                    } else if (buffering) {
                        buffering = false
                        listener.onBuffering(false)
                    }
                }
                Player.STATE_BUFFERING ->
                    if (ready && !buffering) {
                        buffering = true
                        listener.onBuffering(true)
                    }
                Player.STATE_ENDED -> {
                    cachedPosition = p.duration.takeIf { it != C.TIME_UNSET } ?: p.currentPosition
                    listener.onEnded()
                }
                else -> Unit
            }
        }

        override fun onPlayWhenReadyChanged(
            playWhenReady: Boolean,
            reason: Int,
        ) {
            // Only the engine's own pauses: audio focus, becoming noisy. Ours set commandedPlaying first.
            if (!playWhenReady &&
                commandedPlaying &&
                reason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST &&
                reason != Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM
            ) {
                commandedPlaying = false
                listener.onPausedByEngine()
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            player?.let(::updateBufferedRange)
            if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
                cachedPosition = newPosition.positionMs
                listener.onSeekCompleted(newPosition.positionMs)
            } else if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                cachedPosition = newPosition.positionMs
                if (newPosition.mediaItemIndex == oldPosition.mediaItemIndex) {
                    // REPEAT_MODE_ONE wrapped, gaplessly.
                    listener.onLooped()
                } else {
                    // The queued item started, gaplessly: the played one is dropped from the list.
                    val p = player ?: return
                    heldFrameMs = 0L
                    listener.onItemTransition(info(p))
                    main.post {
                        player?.takeIf { it.currentMediaItemIndex > 0 }?.removeMediaItems(
                            0,
                            p.currentMediaItemIndex,
                        )
                    }
                }
            }
        }

        // A DASH EventStream event, or an ID3 text frame (HLS: timed ID3, emsg-wrapped in fMP4):
        // delivered by ExoPlayer at its time.
        override fun onMetadata(metadata: Metadata) {
            val now = player?.currentPosition ?: cachedPosition
            for (i in 0 until metadata.length()) {
                val event =
                    when (val entry = metadata.get(i)) {
                        is EventMessage ->
                            TimedMetadata(
                                schemeIdUri = entry.schemeIdUri,
                                value = entry.value,
                                id = entry.id.toString(),
                                data = entry.messageData.decodeToString(),
                                presentationTimeMs = now,
                                durationMs = entry.durationMs.takeIf { it != C.TIME_UNSET } ?: 0L,
                            )
                        is TextInformationFrame ->
                            TimedMetadata(
                                ID3_SCHEME,
                                entry.id,
                                entry.description.orEmpty(),
                                entry.values.joinToString("\n"),
                                now,
                                0L,
                            )
                        is UrlLinkFrame ->
                            TimedMetadata(
                                ID3_SCHEME,
                                entry.id,
                                entry.description.orEmpty(),
                                entry.url,
                                now,
                                0L,
                            )
                        else -> null
                    } ?: continue
                listener.onTimedMetadata(event)
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (!ready || videoSize.width <= 0 || videoSize.height <= 0) return
            player?.let { listener.onTracks(mediaTracks(it.currentTracks, it.videoFormat)) }
            listener.onVideoSize(displayedWidth(videoSize), displayedHeight(videoSize))
        }

        override fun onSurfaceSizeChanged(
            width: Int,
            height: Int,
        ) {
            // A TextureView's surface arrives after the PlayerView took the player (first layout,
            // a recomposed surface): ExoPlayer then shows whatever its decoder holds, by its own
            // at-or-after rule. While paused, seek back to the frame the player must show. Only on
            // arrival: a resize (the view fitting the video's aspect) keeps the picture, and a
            // seek then would drop it.
            val arrived = width > 0 && height > 0 && !hasSurface
            hasSurface = width > 0 && height > 0
            val p = player ?: return
            if (arrived && !p.playWhenReady && heldFrameMs >= 0) {
                // A seek to the position it is already at keeps the decoder's next frame: aim 1 ms
                // earlier (still the same frame) so it flushes and decodes the held one again.
                val target = frameAlignedTarget(heldFrameMs)
                p.seekTo(if (target == p.currentPosition && target > 0) target - 1 else target)
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            undecodableVideo(tracks).takeUnless { audioOnly }?.let { format ->
                // ExoPlayer plays the sound alone without a word: say why the picture is missing.
                // A codec its extractor does not know (VC-1 in Matroska) is named by nobody.
                val codec = format.sampleMimeType.takeUnless { it == MimeTypes.VIDEO_UNKNOWN }?.let(::codecName)
                player?.stop()
                listener.onCodecError("No ${codec ?: "video"} decoder on this device", codec, emptyList())
                return
            }
            if (ready) listener.onTracks(mediaTracks(tracks, player?.videoFormat))
        }

        override fun onCues(cueGroup: CueGroup) {
            listener.onStyledCues(cueGroup.cues.toSubtitleCues())
        }

        override fun onPlayerError(error: PlaybackException) {
            val kind = classify(error)
            val message = "${error.errorCodeName}: ${error.message}"
            if (kind == SessionErrorKind.Codec) {
                // The format the renderer failed on names the codec; Android offers no remedy.
                val codec = codecName((error as? ExoPlaybackException)?.rendererFormat?.sampleMimeType)
                listener.onCodecError(codec?.let { "No usable $it decoder ($message)" } ?: message, codec, emptyList())
            } else {
                listener.onError(kind, message)
            }
        }
    }

    @Suppress("CyclomaticComplexMethod") // one branch per track field, flat
    private fun info(p: ExoPlayer): MediaInfo {
        var width = p.videoSize.width
        var height = p.videoSize.height
        var frameRate: Float? = null
        var bitrate: Long? = null
        var mime: String? = null
        var channels: Int? = null
        var sampleRate: Int? = null
        var hasVideo = false
        var hasAudio = false
        for (group in p.currentTracks.groups) {
            for (i in 0 until group.length) {
                val f = group.getTrackFormat(i)
                when (group.type) {
                    C.TRACK_TYPE_VIDEO -> {
                        hasVideo = true
                        if (width <= 0) width = f.width
                        if (height <= 0) height = f.height
                        if (f.frameRate > 0) frameRate = f.frameRate
                        if (f.bitrate > 0) bitrate = f.bitrate.toLong()
                        mime = mime ?: f.containerMimeType ?: f.sampleMimeType
                    }
                    C.TRACK_TYPE_AUDIO -> {
                        hasAudio = true
                        if (f.channelCount > 0) channels = f.channelCount
                        if (f.sampleRate > 0) sampleRate = f.sampleRate
                        mime = mime ?: f.containerMimeType ?: f.sampleMimeType
                    }
                }
            }
        }
        // ExoPlayer's video size is already the displayed one; a track format is the stored one.
        if (p.videoSize.width <= 0) {
            val rotation = p.videoFormat?.rotationDegrees ?: 0
            if (rotation == QUARTER_TURN || rotation == THREE_QUARTER_TURN) width = height.also { height = width }
        } else {
            width = displayedWidth(p.videoSize)
            height = displayedHeight(p.videoSize)
        }
        // An audio player never decodes the picture: the file's video track is not media it plays.
        if (audioOnly) hasVideo = false
        return MediaInfo(
            // A live stream is unbounded: its window's duration is no duration (contract: 0).
            durationMs = p.duration.takeIf { it != C.TIME_UNSET && it > 0 && !p.isCurrentMediaItemLive } ?: 0L,
            width = if (hasVideo) width else 0,
            height = if (hasVideo) height else 0,
            hasVideo = hasVideo,
            hasAudio = hasAudio,
            title = p.mediaMetadata.title?.toString(),
            mimeType = mime,
            bitrate = bitrate,
            frameRate = frameRate,
            audioChannels = channels,
            audioSampleRate = sampleRate,
        )
    }

    private fun updateBufferedRange(player: Player) {
        // bufferedPosition ends in the current item. totalBufferedDuration can include a queued item.
        val start = player.currentPosition
        val end = player.bufferedPosition
        bufferedRange = if (end > start) BufferedRange(start / MS_PER_S, end / MS_PER_S) else null
    }

    private fun pollPosition() {
        if (released) return
        player?.let {
            cachedPosition = it.currentPosition
            bufferedAheadMs = it.totalBufferedDuration
            updateBufferedRange(it)
            cachedWindow =
                if (it.isCurrentMediaItemLive && it.isCurrentMediaItemSeekable) {
                    val window = it.currentTimeline.getWindow(it.currentMediaItemIndex, Timeline.Window())
                    window.durationMs.takeIf { d -> d != C.TIME_UNSET && d > 0 }?.let { d -> 0L..d }
                } else {
                    null
                }
        }
        main.postDelayed(::pollPosition, POLL_MS)
    }

    private fun onMain(block: () -> Unit) {
        if (released) return
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { if (!released) block() }
    }

    override fun play() =
        onMain {
            commandedPlaying = true
            heldFrameMs = -1
            player?.play()
        }

    override fun pause() =
        onMain {
            commandedPlaying = false
            player?.pause()
            heldFrameMs = presentedMs.takeIf { it >= 0 } ?: cachedPosition
        }

    override fun seekTo(positionMs: Long) =
        onMain {
            cachedPosition = positionMs
            if (seekMode == SeekMode.CLOSEST_SYNC) {
                // The key frame's position comes back with DISCONTINUITY_REASON_SEEK_ADJUSTMENT.
                heldFrameMs = -1
                player?.seekTo(positionMs)
            } else {
                if (player?.playWhenReady == false) heldFrameMs = positionMs
                player?.seekTo(frameAlignedTarget(positionMs))
            }
        }

    @Volatile private var seekMode = SeekMode.EXACT

    override val seeksToKeyFrames: Boolean get() = true

    override fun setSeekMode(mode: SeekMode) =
        onMain {
            seekMode = mode
            player?.setSeekParameters(
                if (mode == SeekMode.CLOSEST_SYNC) SeekParameters.CLOSEST_SYNC else SeekParameters.EXACT,
            )
        }

    /**
     * ExoPlayer shows the first frame at or after the seek position; the contract wants the frame
     * containing it. Aiming 1 ms before the start of that frame lands on it.
     */
    private fun frameAlignedTarget(positionMs: Long): Long {
        val fps =
            frameRate.takeIf { it > 0f } ?: player?.videoFormat?.frameRate?.takeIf { it > 0f } ?: return positionMs
        val frame = kotlin.math.floor(positionMs * fps / MS_PER_S + FRAME_EPSILON)
        val start = kotlin.math.floor(frame * MS_PER_S / fps).toLong()
        return if (frame <= 0.0) 0L else (start - 1).coerceAtLeast(0L)
    }

    override fun setVolume(volume: Float) = onMain { player?.volume = volume }

    override fun setRate(rate: Float) =
        onMain {
            this.rate = rate
            player?.playbackParameters = PlaybackParameters(rate, if (preservesPitch) 1f else rate)
        }

    private var rate = 1f
    private var preservesPitch = true

    override fun setPreservesPitch(preserves: Boolean) =
        onMain {
            preservesPitch = preserves
            player?.playbackParameters = PlaybackParameters(rate, if (preserves) 1f else rate)
        }

    override val skipsSilence: Boolean get() = true

    override fun setAudioEffects(
        loudnessGainDb: Float,
        bands: List<EqualizerBand>,
    ) = effects.set(loudnessGainDb, bands)

    override val outputLevelDb: Float? get() = effects.levelDb

    override fun setSkipSilence(skip: Boolean) = onMain { player?.skipSilenceEnabled = skip }

    override val loopsNatively: Boolean get() = true

    override val queuesNext: Boolean get() = true

    override fun queueNext(item: MediaItem) =
        onMain {
            val p = player ?: return@onMain
            clearQueued(p)
            p.addMediaItem(item.toExoMediaItem())
        }

    override fun clearNext() = onMain { player?.let(::clearQueued) }

    // A track id is "<group>:<track>" in the player's current tracks.
    override fun selectTrack(id: String) =
        onMain {
            val p = player ?: return@onMain
            val (gi, ti) = id.split(':').map { it.toIntOrNull() ?: return@onMain }
            val group = p.currentTracks.groups.getOrNull(gi) ?: return@onMain
            if (ti !in 0 until group.length) return@onMain
            p.trackSelectionParameters =
                p.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(group.type, false)
                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, ti))
                    .build()
        }

    override fun clearTrackSelection(type: TrackType) =
        onMain {
            val p = player ?: return@onMain
            val c = trackTypeOf(type)
            p.trackSelectionParameters =
                p.trackSelectionParameters
                    .buildUpon()
                    .clearOverridesOfType(c)
                    .setTrackTypeDisabled(c, type == TrackType.TEXT)
                    .build()
            if (type == TrackType.TEXT) listener.onStyledCues(emptyList())
        }

    private fun clearQueued(p: ExoPlayer) {
        val after = p.currentMediaItemIndex + 1
        if (p.mediaItemCount > after) p.removeMediaItems(after, p.mediaItemCount)
    }

    override fun setLooping(looping: Boolean) =
        onMain { player?.repeatMode = if (looping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF }

    override val positionMs: Long get() = cachedPosition

    override val stats: PlaybackStats
        get() =
            PlaybackStats(
                renderedFrames = renderedFrames,
                droppedFrames = droppedFrames,
                bufferedAheadMs = bufferedAheadMs,
                bytesReceived = meter.bytesReceived,
                downloadBitsPerSecond = meter.bitsPerSecond,
            )

    /** The frame on the [AndroidVideoOutput]'s view, at the video's size; null without a picture. */
    override suspend fun captureFrame(): VideoFrame? {
        if (released) return null
        val view = withContext(Dispatchers.Main) { videoOutput.view } ?: return null
        val size = withContext(Dispatchers.Main) { player?.videoSize } ?: return null
        val width = displayedWidth(size).takeIf { it > 0 } ?: return null
        val height = displayedHeight(size).takeIf { it > 0 } ?: return null
        val bitmap = captureView(view, width, height) ?: return null
        return withContext(Dispatchers.Default) {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            VideoFrame(bitmap.width, bitmap.height, pixels).also { bitmap.recycle() }
        }
    }

    override val seekableMs: LongRange? get() = cachedWindow

    override val displayedFrameMs: Long? get() = presentedMs.takeIf { it >= 0 }

    override fun release() {
        if (released) return
        // Released on the main looper and waited for: nothing of this session survives release().
        val done = CountDownLatch(1)
        val work = {
            released = true
            main.removeCallbacksAndMessages(null)
            videoOutput.player = null
            player?.release()
            player = null
            done.countDown()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) work() else main.post(work)
        done.await(RELEASE_TIMEOUT_S, TimeUnit.SECONDS)
    }

    private companion object {
        const val POLL_MS = 50L
        const val DEBUG_EVENTS = false
        const val MIN_BUFFER_MS = 15_000
        const val MAX_BUFFER_MS = 50_000
        const val START_BUFFER_MS = 250
        const val REBUFFER_MS = 1_000
        const val QUARTER_TURN = 90
        const val THREE_QUARTER_TURN = 270
        const val RELEASE_TIMEOUT_S = 5L

        fun classify(e: PlaybackException): SessionErrorKind =
            when (e.errorCode) {
                PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
                PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
                -> SessionErrorKind.Source
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
                -> SessionErrorKind.Network
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                -> SessionErrorKind.Codec
                else -> SessionErrorKind.Unknown
            }
    }
}

/** The ExoPlayer a `PlayerView` shows; observable so the surface follows reopened sessions. */
@InternalMediaPlayerApi
public class AndroidVideoOutput internal constructor() {
    /** The session's player, null once released. */
    public var player: ExoPlayer? by mutableStateOf(null)
        internal set

    /**
     * The `TextureView` or `SurfaceView` the player renders into, set by the surface while it
     * shows this output (main thread); what a frame capture reads.
     */
    public var view: View? = null
}

/** [view]'s picture scaled to [width] × [height]: a TextureView's bitmap, a SurfaceView through PixelCopy (API 24+). */
private suspend fun captureView(
    view: View,
    width: Int,
    height: Int,
): Bitmap? =
    when (view) {
        is TextureView ->
            withContext(
                Dispatchers.Main,
            ) { if (view.isAvailable) view.getBitmap(width, height) else null }
        is SurfaceView ->
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                null
            } else {
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                suspendCancellableCoroutine { cont ->
                    val handler = Handler(Looper.getMainLooper())
                    handler.post {
                        val surface = view.holder.surface
                        if (surface == null || !surface.isValid) {
                            cont.resume(null)
                        } else {
                            PixelCopy.request(view, bitmap, { result ->
                                cont.resume(bitmap.takeIf { result == PixelCopy.SUCCESS })
                            }, handler)
                        }
                    }
                }
            }
        else -> null
    }

private fun trackTypeOf(type: TrackType): Int =
    when (type) {
        TrackType.AUDIO -> C.TRACK_TYPE_AUDIO
        TrackType.VIDEO -> C.TRACK_TYPE_VIDEO
        TrackType.TEXT -> C.TRACK_TYPE_TEXT
    }

/** The media's video format when the device decodes none of its video tracks, else null. */
private fun undecodableVideo(tracks: Tracks): Format? {
    val video = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
    if (video.isEmpty() || video.any { g -> (0 until g.length).any(g::isTrackSupported) }) return null
    return video.first().getTrackFormat(0)
}

/**
 * The player's tracks the common code knows: audio, video, text, the supported ones. An adaptive
 * video group selects all its variants: the selected one is the variant on screen ([playing]).
 */
@UnstableApi
private fun mediaTracks(
    tracks: Tracks,
    playing: Format?,
): List<MediaTrack> =
    buildList {
        tracks.groups.forEachIndexed { gi, group ->
            val type =
                when (group.type) {
                    C.TRACK_TYPE_AUDIO -> TrackType.AUDIO
                    C.TRACK_TYPE_VIDEO -> TrackType.VIDEO
                    C.TRACK_TYPE_TEXT -> TrackType.TEXT
                    else -> return@forEachIndexed
                }
            for (ti in 0 until group.length) {
                val f = group.getTrackFormat(ti)
                // A video variant the device cannot decode is never one to pick: left out. An
                // audio or text track is listed, unsupported, so the app can tell the user why.
                val supported = group.isTrackSupported(ti)
                if (!supported && type == TrackType.VIDEO) continue
                add(
                    MediaTrack(
                        id = "$gi:$ti",
                        type = type,
                        label = f.label,
                        language = f.language,
                        width = f.width.coerceAtLeast(0),
                        height = f.height.coerceAtLeast(0),
                        bitrate = f.bitrate.takeIf { it > 0 } ?: f.peakBitrate.coerceAtLeast(0),
                        codec = codecName(f.sampleMimeType),
                        isSupported = supported,
                        selected =
                            group.isTrackSelected(ti) &&
                                (
                                    type != TrackType.VIDEO ||
                                        playing == null ||
                                        f.width == playing.width &&
                                        f.height == playing.height
                                ),
                    ),
                )
            }
        }
    }

/** The default policy, except that an HTTP 4xx answer is final instead of being retried. */
@UnstableApi
private object NoRetryOnRefusal : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val e = info.exception
        if (e is HttpDataSource.InvalidResponseCodeException &&
            e.responseCode in HTTP_CLIENT_ERRORS
        ) {
            return androidx.media3.common.C.TIME_UNSET
        }
        return super.getRetryDelayMsFor(info)
    }
}

/** The displayed size: ExoPlayer applies rotation itself except where it reports it as unapplied. */
@Suppress("DEPRECATION")
private fun displayedWidth(v: VideoSize): Int = if (v.unappliedRotationDegrees % HALF_TURN != 0) v.height else v.width

@Suppress("DEPRECATION")
private fun displayedHeight(v: VideoSize): Int = if (v.unappliedRotationDegrees % HALF_TURN != 0) v.width else v.height

private const val US_PER_MS = 1_000L
private const val MS_PER_S = 1_000.0
private const val FRAME_EPSILON = 1e-6
private const val US_PER_S = 1_000_000f
private const val MAX_FRAME_INTERVAL_US = 100_000L
private const val HALF_TURN = 180
private const val HTTP_CLIENT_ERROR_FIRST = 400
private const val HTTP_CLIENT_ERROR_LAST = 499
private val HTTP_CLIENT_ERRORS = HTTP_CLIENT_ERROR_FIRST..HTTP_CLIENT_ERROR_LAST

private fun MediaItem.toExoMediaItem(): ExoMediaItem {
    val type =
        when (format) {
            AdaptiveFormat.HLS -> MimeTypes.APPLICATION_M3U8
            AdaptiveFormat.DASH -> MimeTypes.APPLICATION_MPD
            null -> null
        }
    return ExoMediaItem
        .Builder()
        .setUri(uri)
        .setMimeType(type)
        .build()
}
