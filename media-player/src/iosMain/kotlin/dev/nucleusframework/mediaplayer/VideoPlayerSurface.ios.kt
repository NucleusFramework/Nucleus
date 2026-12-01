package dev.nucleusframework.mediaplayer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.UIKitView
import dev.nucleusframework.mediaplayer.ios.IosVideoOutput
import dev.nucleusframework.mediaplayer.util.FullScreenLayout
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCClass
import kotlinx.cinterop.cValue
import platform.AVFoundation.AVLayerVideoGravityResize
import platform.AVFoundation.AVLayerVideoGravityResizeAspect
import platform.AVFoundation.AVLayerVideoGravityResizeAspectFill
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerLayer
import platform.AVKit.AVPictureInPictureController
import platform.CoreGraphics.CGRect
import platform.Foundation.NSCoder
import platform.UIKit.UIColor
import platform.UIKit.UIView
import platform.UIKit.UIViewMeta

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
        val player = ((playerState as? DefaultVideoPlayerState)?.videoOutput as? IosVideoOutput)?.player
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
                    view.videoGravity =
                        when (contentScale) {
                            ContentScale.Crop, ContentScale.FillHeight, ContentScale.FillWidth ->
                                AVLayerVideoGravityResizeAspectFill
                            ContentScale.FillBounds -> AVLayerVideoGravityResize
                            else -> AVLayerVideoGravityResizeAspect
                        }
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
