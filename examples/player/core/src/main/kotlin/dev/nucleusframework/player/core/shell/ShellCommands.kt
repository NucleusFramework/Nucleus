package dev.nucleusframework.player.core.shell

import dev.nucleusframework.player.core.feature.FeatureId
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** What a feature asks of the shell: the features never see each other or the windows. */
sealed interface ShellRequest {
    /** Opens (or brings back) the [Slot.Tool][dev.nucleusframework.player.core.feature.Slot.Tool] window of [feature]. */
    data class OpenTool(
        val feature: FeatureId,
    ) : ShellRequest

    data class CloseTool(
        val feature: FeatureId,
    ) : ShellRequest

    data object ToggleSidebar : ShellRequest
}

/** The bus from features to the shell. */
@SingleIn(AppScope::class)
@Inject
class ShellCommands {
    private val flow = MutableSharedFlow<ShellRequest>(extraBufferCapacity = 16)
    val requests: SharedFlow<ShellRequest> = flow.asSharedFlow()

    fun send(request: ShellRequest) {
        flow.tryEmit(request)
    }
}
