package dev.nucleusframework.player.core.mvi

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.logging.Level
import java.util.logging.Logger

/** Pure state transition: the only place a screen's state changes. */
fun interface Reducer<S, E> {
    fun reduce(
        state: S,
        event: E,
    ): S
}

/**
 * MVVM shell, MVI flow, as in the Lab: the UI sends [I]ntents, [handle] talks to gateways and
 * turns what happened into [E]vents, the [Reducer] folds them into [S]tate, and [F]ffects fire
 * once (a picker to open, a window to show).
 */
abstract class MviViewModel<S : Any, I : Any, E : Any, F : Any>(
    initialState: S,
    private val reducer: Reducer<S, E>,
) : ViewModel() {
    private val mutableState = MutableStateFlow(initialState)
    val state: StateFlow<S> = mutableState.asStateFlow()

    private val effectChannel = Channel<F>(Channel.BUFFERED)
    val effects: Flow<F> = effectChannel.receiveAsFlow()

    private val failures =
        CoroutineExceptionHandler { _, error ->
            Logger.getLogger(javaClass.name).log(Level.WARNING, "Unhandled failure", error)
        }

    fun onIntent(intent: I) {
        viewModelScope.launch(failures) { handle(intent) }
    }

    protected abstract suspend fun handle(intent: I)

    protected fun dispatch(event: E) {
        mutableState.update { reducer.reduce(it, event) }
    }

    protected suspend fun emit(effect: F) {
        effectChannel.send(effect)
    }

    protected fun launch(block: suspend () -> Unit): Job = viewModelScope.launch(failures) { block() }

    /** Runs blocking work (files, pickers) off the UI thread. */
    protected suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }
}
