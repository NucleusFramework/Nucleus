package dev.nucleusframework.tray

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive

/** The most recent native registration status of one [Tray] icon. */
public enum class TrayAvailability {
    /** No registration result yet. */
    Initializing,

    /** The backend reports this icon as registered. It may still be in an overflow menu. */
    Available,

    /** Registration could not be confirmed. A later check can report [Available]. */
    Unavailable,

    /** The icon has left composition. This state is final. */
    Disposed,
}

/**
 * Observes a single icon for one lifetime. Pass a separate instance to each [Tray].
 * Create a fresh state when adding an icon again after disposal.
 */
public class TrayState {
    private val current = MutableStateFlow(TrayAvailability.Initializing)

    /** Read this flow without calling the desktop backend on the caller's thread. */
    public val availability: StateFlow<TrayAvailability> = current.asStateFlow()

    internal fun report(value: TrayAvailability) {
        current.update { if (it == TrayAvailability.Disposed) it else value }
    }

    internal suspend fun observe(isAvailable: () -> Boolean) {
        while (currentCoroutineContext().isActive && current.value != TrayAvailability.Disposed) {
            val available =
                try {
                    isAvailable()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                } catch (_: LinkageError) {
                    false
                }
            report(if (available) TrayAvailability.Available else TrayAvailability.Unavailable)
            delay(POLL_INTERVAL_MS)
        }
    }

    private companion object {
        const val POLL_INTERVAL_MS = 250L
    }
}

/** Remembers the state of one [Tray]. Call it in the same conditional scope as the icon. */
@Composable
public fun rememberTrayState(): TrayState = remember { TrayState() }
