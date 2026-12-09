package dev.nucleusframework.mediaplayer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.UIKitView
import dev.nucleusframework.mediaplayer.ios.IosSampleVideoOutput
import dev.nucleusframework.mediaplayer.util.FullScreenLayout
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCClass
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.cValue
import platform.AVFoundation.AVLayerVideoGravityResize
import platform.AVFoundation.AVLayerVideoGravityResizeAspect
import platform.AVFoundation.AVLayerVideoGravityResizeAspectFill
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerLayer
import platform.AVKit.AVPictureInPictureController
import platform.AVKit.AVPictureInPictureControllerContentSource
import platform.AVKit.AVPictureInPictureSampleBufferPlaybackDelegateProtocol
import platform.AVKit.create
import platform.CoreGraphics.CGRect
import platform.CoreMedia.CMTime
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.CMTimeRange
import platform.CoreMedia.CMTimeRangeMake
import platform.CoreMedia.CMVideoDimensions
import platform.Foundation.NSCoder
import platform.QuartzCore.CALayer
import platform.QuartzCore.CATransaction
import platform.UIKit.UIColor
import platform.UIKit.UIView
import platform.UIKit.UIViewMeta
import platform.darwin.NSObject

/** Renders [playerState] in an AVPlayerLayer, with [overlay] drawn on top. */
@Composable
public actual fun VideoPlayerSurface(
    playerState: VideoPlayerState,
    modifier: Modifier,
    contentScale: ContentScale,
    overlay: @Composable () -> Unit,
) {
    if (playerState.isFullscreen) {
        FullScreenLayout(onDismissRequest = { playerState.isFullscreen = false }) {
            IosVideo(playerState, Modifier.fillMaxSize().background(Color.Black), contentScale, overlay)
        }
    } else {
        IosVideo(playerState, modifier, contentScale, overlay)
    }
}

@OptIn(ExperimentalForeignApi::class)
@Composable
private fun IosVideo(
    playerState: VideoPlayerState,
    modifier: Modifier,
    contentScale: ContentScale,
    overlay: @Composable () -> Unit,
) {
    VideoSurfaceLayout(playerState, modifier, overlay) {
        val playback = (playerState as? DefaultVideoPlayerState)?.playback
        val sampleOutput = playback?.sampleVideoOutput
        if (sampleOutput != null && playerState.hasMedia) {
            SampleBufferVideo(playerState, sampleOutput, contentScale)
            return@VideoSurfaceLayout
        }
        val player = playback?.avPlayer
        if (player != null && playerState.hasMedia) {
            UIKitView(
                modifier = Modifier.fillMaxSize(),
                factory = {
                    PlayerUIView(frame = cValue<CGRect>()).apply {
                        backgroundColor = UIColor.blackColor
                        clipsToBounds = true
                        val state = playerState as? IosVideoPlayerState
                        val layer = layer as? AVPlayerLayer
                        if (state != null &&
                            layer != null &&
                            AVPictureInPictureController.isPictureInPictureSupported()
                        ) {
                            state.pipController = AVPictureInPictureController(playerLayer = layer)
                        }
                    }
                },
                update = { view ->
                    view.player = player
                    view.videoGravity = gravityOf(contentScale)
                },
                onRelease = { view -> view.player = null },
            )
        }
    }
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private class PlayerUIView : UIView {
    companion object : UIViewMeta() {
        override fun layerClass(): ObjCClass = AVPlayerLayer
    }

    constructor(frame: CValue<CGRect>) : super(frame)
    constructor(coder: NSCoder) : super(coder)

    var player: AVPlayer?
        get() = (layer as? AVPlayerLayer)?.player
        set(value) {
            (layer as? AVPlayerLayer)?.player = value
        }

    var videoGravity: String?
        get() = (layer as? AVPlayerLayer)?.videoGravity
        set(value) {
            (layer as? AVPlayerLayer)?.videoGravity = value
        }
}

private fun gravityOf(contentScale: ContentScale): String? =
    when (contentScale) {
        ContentScale.Crop, ContentScale.FillHeight, ContentScale.FillWidth -> AVLayerVideoGravityResizeAspectFill
        ContentScale.FillBounds -> AVLayerVideoGravityResize
        else -> AVLayerVideoGravityResizeAspect
    }

/**
 * A demuxed session's video (Matroska / WebM, Ogg, FLV): its `AVSampleBufferDisplayLayer` hosted
 * in a view, picture-in-picture through the sample-buffer content source.
 */
@OptIn(ExperimentalForeignApi::class, InternalMediaPlayerApi::class)
@Composable
private fun SampleBufferVideo(
    playerState: VideoPlayerState,
    output: IosSampleVideoOutput,
    contentScale: ContentScale,
) {
    UIKitView(
        modifier = Modifier.fillMaxSize(),
        factory = {
            SampleLayerView(frame = cValue<CGRect>()).apply {
                backgroundColor = UIColor.blackColor
                clipsToBounds = true
                hosted = output.layer
                val state = playerState as? IosVideoPlayerState
                if (state != null && AVPictureInPictureController.isPictureInPictureSupported()) {
                    val delegate = SamplePipDelegate(state)
                    pipDelegate = delegate
                    state.pipController =
                        AVPictureInPictureController(
                            contentSource =
                                AVPictureInPictureControllerContentSource.create(
                                    sampleBufferDisplayLayer = output.layer,
                                    playbackDelegate = delegate,
                                ),
                        )
                }
            }
        },
        update = { view ->
            view.hosted = output.layer
            output.layer.videoGravity = gravityOf(contentScale)
        },
        onRelease = { view -> view.hosted = null },
    )
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private class SampleLayerView : UIView {
    constructor(frame: CValue<CGRect>) : super(frame)
    constructor(coder: NSCoder) : super(coder)

    /** Keeps the picture-in-picture delegate alive as long as the view (the controller holds it weakly). */
    var pipDelegate: NSObject? = null

    var hosted: CALayer? = null
        set(value) {
            if (field === value) return
            field?.removeFromSuperlayer()
            field = value
            value?.let {
                layer.addSublayer(it)
                it.frame = bounds
            }
        }

    override fun layoutSubviews() {
        super.layoutSubviews()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        hosted?.frame = bounds
        CATransaction.commit()
    }
}

/** Picture-in-picture's playback controls, routed to the player. */
@OptIn(ExperimentalForeignApi::class)
private class SamplePipDelegate(
    private val state: VideoPlayerState,
) : NSObject(),
    AVPictureInPictureSampleBufferPlaybackDelegateProtocol {
    override fun pictureInPictureController(
        pictureInPictureController: AVPictureInPictureController,
        setPlaying: Boolean,
    ) {
        if (setPlaying) state.play() else state.pause()
    }

    override fun pictureInPictureControllerTimeRangeForPlayback(
        pictureInPictureController: AVPictureInPictureController,
    ): CValue<CMTimeRange> =
        CMTimeRangeMake(CMTimeMake(0, MILLIS), CMTimeMake((state.duration * MILLIS).toLong(), MILLIS))

    override fun pictureInPictureControllerIsPlaybackPaused(
        pictureInPictureController: AVPictureInPictureController,
    ): Boolean = !state.isPlaying

    @ObjCSignatureOverride
    override fun pictureInPictureController(
        pictureInPictureController: AVPictureInPictureController,
        didTransitionToRenderSize: CValue<CMVideoDimensions>,
    ) = Unit

    @ObjCSignatureOverride
    override fun pictureInPictureController(
        pictureInPictureController: AVPictureInPictureController,
        skipByInterval: CValue<CMTime>,
        completionHandler: () -> Unit,
    ) {
        val seconds = state.currentTime + CMTimeGetSeconds(skipByInterval)
        state.seekTo((seconds / state.duration * SLIDER_RANGE).toFloat().coerceIn(0f, SLIDER_RANGE.toFloat()))
        completionHandler()
    }
}

private const val MILLIS = 1000
private const val SLIDER_RANGE = 1000.0
