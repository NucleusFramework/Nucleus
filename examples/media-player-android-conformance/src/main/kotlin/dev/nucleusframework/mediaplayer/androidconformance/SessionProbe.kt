package dev.nucleusframework.mediaplayer.androidconformance

import android.content.ComponentName
import android.content.Context
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import dev.nucleusframework.mediaplayer.conformance.SystemSessionProbe
import dev.nucleusframework.mediaplayer.session.NucleusPlaybackService
import dev.nucleusframework.mediaplayer.session.SessionCommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** The system's view of the session: a MediaController through [NucleusPlaybackService]. */
@UnstableApi
internal suspend fun sessionProbe(context: Context): SystemSessionProbe {
    val controller =
        withContext(Dispatchers.Main) {
            val token = SessionToken(context, ComponentName(context, NucleusPlaybackService::class.java))
            val future = MediaController.Builder(context, token).buildAsync()
            suspendCancellableCoroutine { c ->
                future.addListener({ c.resume(future.get()) }, ContextCompat.getMainExecutor(context))
            }
        }
    return object : SystemSessionProbe {
        override suspend fun shown(): Pair<String?, Boolean>? =
            withContext(Dispatchers.Main) {
                controller.mediaMetadata.title
                    ?.toString()
                    ?.let { it to controller.playWhenReady }
            }

        override suspend fun send(command: SessionCommand) =
            withContext(Dispatchers.Main) {
                when (command) {
                    SessionCommand.Play -> controller.play()
                    SessionCommand.Pause -> controller.pause()
                    SessionCommand.Next -> controller.seekToNext()
                    SessionCommand.Previous -> controller.seekToPrevious()
                    is SessionCommand.SeekTo -> controller.seekTo(command.positionMs)
                    else -> Unit
                }
            }
    }
}
