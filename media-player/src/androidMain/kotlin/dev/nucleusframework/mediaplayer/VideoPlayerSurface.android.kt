package dev.nucleusframework.mediaplayer

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import dev.nucleusframework.mediaplayer.android.AndroidVideoOutput
import dev.nucleusframework.mediaplayer.util.FullScreenLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Renders [playerState] in a Media3 TextureView, with [overlay] drawn on top. */
@Composable
public actual fun VideoPlayerSurface(
    playerState: VideoPlayerState,
    modifier: Modifier,
    contentScale: ContentScale,
    overlay: @Composable () -> Unit,
) {
    VideoPlayerSurface(playerState, modifier, contentScale, SurfaceType.TextureView, overlay)
}

/** [VideoPlayerSurface] rendering into the given [SurfaceType]. */
@Composable
public fun VideoPlayerSurface(
    playerState: VideoPlayerState,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
    surfaceType: SurfaceType = SurfaceType.TextureView,
    overlay: @Composable () -> Unit = {},
) {
    if (LocalInspectionMode.current) {
        VideoPlayerSurfacePreview(modifier = modifier, overlay = overlay)
        return
    }
    val android = playerState as? AndroidVideoPlayerState
    AutoPipEffect(playerState)
    // Leaving picture-in-picture also leaves the fullscreen layout it needed.
    LaunchedEffect(playerState.isPipActive) {
        if (android != null && !playerState.isPipActive && android.isPipFullScreen) {
            delay(PIP_EXIT_DELAY_MS)
            android.togglePipFullScreen()
        }
    }
    if (playerState.isFullscreen || android?.isPipFullScreen == true) {
        FullScreenLayout(modifier = Modifier, onDismissRequest = { playerState.toggleFullscreen() }) {
            PlayerContent(
                playerState,
                Modifier.fillMaxSize().background(Color.Black),
                contentScale,
                surfaceType,
                overlay,
            )
        }
    } else {
        PlayerContent(playerState, modifier, contentScale, surfaceType, overlay)
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun PlayerContent(
    playerState: VideoPlayerState,
    modifier: Modifier,
    contentScale: ContentScale,
    surfaceType: SurfaceType,
    overlay: @Composable () -> Unit,
) {
    VideoSurfaceLayout(playerState, modifier, overlay) {
        val output = (playerState as? DefaultVideoPlayerState)?.playback?.videoOutput as? AndroidVideoOutput
        val player = output?.player
        // Created once the media is ready, so the view is laid out at the video's aspect from the
        // start: a TextureView resized after its first frame (the view fitting the aspect late)
        // drops the picture. The session then re-shows the held frame on the new surface.
        if (player != null && playerState.hasMedia) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    createPlayerView(context, surfaceType).apply {
                        useController = false
                        defaultArtwork = null
                        setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                        setBackgroundColor(android.graphics.Color.TRANSPARENT)
                        // Subtitles are the common Compose layer.
                        subtitleView?.visibility = View.GONE
                    }
                },
                update = { view ->
                    if (view.player !== player) view.player = player
                    // What a frame capture reads (MediaPlaybackState.captureFrame).
                    output.view = view.videoSurfaceView
                    view.resizeMode = resizeModeOf(contentScale)
                },
                onReset = { view -> view.detach(output) },
                onRelease = { view -> view.detach(output) },
            )
        }
    }
}

private fun PlayerView.detach(output: AndroidVideoOutput) {
    if (output.view === videoSurfaceView) output.view = null
    player = null
}

@OptIn(UnstableApi::class)
private fun resizeModeOf(contentScale: ContentScale): Int =
    when (contentScale) {
        ContentScale.Crop -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        ContentScale.FillBounds -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        ContentScale.FillWidth -> AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH
        ContentScale.FillHeight -> AspectRatioFrameLayout.RESIZE_MODE_FIXED_HEIGHT
        else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
    }

@OptIn(UnstableApi::class)
private fun createPlayerView(
    context: Context,
    surfaceType: SurfaceType,
): PlayerView {
    val layout =
        when (surfaceType) {
            SurfaceType.SurfaceView -> R.layout.player_view_surface
            SurfaceType.TextureView -> R.layout.player_view_texture
        }
    return LayoutInflater.from(context).inflate(layout, null) as PlayerView
}

/**
 * Enters picture-in-picture when the activity pauses (the user leaves the app) while
 * [VideoPlayerState.isPipEnabled] is on. [VideoPlayerSurface] applies it already; call it yourself
 * only around a surface of your own.
 */
@Composable
public fun AutoPipEffect(playerState: VideoPlayerState) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    DisposableEffect(lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE && playerState.isPipEnabled) {
                    scope.coroutineContext[MonotonicFrameClock]?.let { clock ->
                        (context as? ComponentActivity)?.lifecycleScope?.launch(Dispatchers.Main + clock) {
                            playerState.enterPip()
                        }
                    }
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}

private const val PIP_EXIT_DELAY_MS = 300L
