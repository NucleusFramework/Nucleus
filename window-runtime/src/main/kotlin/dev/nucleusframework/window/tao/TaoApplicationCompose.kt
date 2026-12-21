package dev.nucleusframework.window.tao

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.runtime.Applier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.TaoGraphicsResourceCacheAccess
import dev.nucleusframework.window.tao.dispatch.TaoMainDispatcher
import dev.nucleusframework.window.tao.ffi.NativeTaoBridge
import dev.nucleusframework.window.tao.scene.ensureSkikoComposeBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.system.exitProcess

/**
 * Top-level launcher for the Tao backend. Mirrors Compose Desktop's
 * `application { }` but pumps the Compose runtime through Tao's event loop
 * via [TaoMainDispatcher] (single-threaded model — no AWT EDT).
 *
 * Must be called from the macOS main thread (process thread 0). In a GraalVM
 * native-image build this is automatic; on a regular JVM, launch with
 * `-XstartOnFirstThread`.
 *
 * Inside [content] you may call `@Composable` [DecoratedWindow]s, use
 * `LaunchedEffect`/`DisposableEffect`, observe `MutableState`, etc. The
 * composition lives until [ApplicationScope.exitApplication] is called.
 *
 * Once the Tao event loop returns, the default is to terminate the JVM:
 * `exitProcess(0)` on a normal quit, `exitProcess(1)` after a fatal error
 * (#622 — already logged at SEVERE and shown in the native error dialog by
 * then, and reported to [Thread.getDefaultUncaughtExceptionHandler] before
 * exiting so JVM crash reporters still receive it). A forced exit is the
 * default because Compose/Skiko initialisation indirectly touches AWT, which
 * spawns the non-daemon EDT, and that thread keeps the JVM alive long after
 * the Tao loop has shut down. Mirrors Compose Desktop's `application { … }`
 * (which also force-exits the process).
 *
 * Pass [exitProcessOnExit] `false` to return normally instead, matching
 * Compose Desktop's `application(exitProcessOnExit = false)`. A fatal error
 * is then rethrown to the caller after the same SEVERE log.
 */
@OptIn(ExperimentalFoundationApi::class)
@Suppress("TooGenericExceptionCaught", "SwallowedException")
public fun taoApplication(
    exitProcessOnExit: Boolean = true,
    content: @Composable ApplicationScope.() -> Unit,
) {
    check(NativeTaoBridge.isLoaded) {
        "nucleus_tao native library is not available — supported targets: " +
            "macOS (arm64/x86_64), Windows (x64/aarch64), Linux (x64/aarch64)."
    }

    // A fatal dispatch failure (#622) is rethrown by TaoApplication.run after
    // the loop exits — it was already logged at SEVERE and shown in the native
    // error dialog, so here it only needs to become a non-zero exit when
    // [exitProcessOnExit] is true. A plain rethrow would skip exitProcess(0)
    // below and the non-daemon AWT EDT would keep the dead process alive.
    try {
        runTaoComposeLoop(exitProcessOnExit, content)
        // Recheck: reportFatal can fire from a non-main thread (the coroutine
        // exception handler runs on the failing coroutine's thread) after
        // run()'s own post-loop check already passed — without this a genuine
        // fatal would fall through to a clean finish.
        TaoApplication.rethrowPendingFatal()
    } catch (t: Throwable) {
        finishTaoApplication(exitProcessOnExit, failure = t)
        return
    }
    finishTaoApplication(exitProcessOnExit, failure = null)
}

/**
 * After the Tao loop has stopped: force-exit the process, return to the
 * caller, or rethrow [failure]. [exit] is `exitProcess` in production and
 * [uncaughtExceptionHandler] defaults to the JVM's default handler; tests
 * inject both so this path can run inside the test JVM without side effects.
 */
internal fun finishTaoApplication(
    exitProcessOnExit: Boolean,
    failure: Throwable?,
    exit: (Int) -> Unit = { exitProcess(it) },
    uncaughtExceptionHandler: Thread.UncaughtExceptionHandler? = Thread.getDefaultUncaughtExceptionHandler(),
) {
    if (failure != null) {
        // Anything that is NOT the already-handled fatal (broken native lib,
        // wrong-thread init failure, …) would otherwise vanish with exit
        // code 1 and zero output — log it before exiting or rethrowing.
        if (!TaoApplication.isReportedFatal(failure)) {
            composeEntryLogger.log(Level.SEVERE, "taoApplication failed", failure)
        }
        if (exitProcessOnExit) {
            // `exit(1)` bypasses the JVM's normal uncaught-exception path, so
            // crash reporters installed via Thread.setDefaultUncaughtExceptionHandler
            // (e.g. Sentry) would never see the fatal error. When exitProcessOnExit
            // is false, rethrowing below lets the caller or JVM handle it once.
            notifyUncaughtExceptionHandler(uncaughtExceptionHandler, failure)
            exit(1)
            return
        }
        throw failure
    }
    if (exitProcessOnExit) {
        exit(0)
    }
}

@Suppress("TooGenericExceptionCaught")
private fun notifyUncaughtExceptionHandler(
    handler: Thread.UncaughtExceptionHandler?,
    failure: Throwable,
) {
    if (handler == null) return
    try {
        handler.uncaughtException(Thread.currentThread(), failure)
    } catch (handlerFailure: Throwable) {
        // A failing handler must not skip exit(1) and leave the AWT EDT keeping a dead process alive.
        composeEntryLogger.log(Level.SEVERE, "UncaughtExceptionHandler failed", handlerFailure)
    }
}

private val composeEntryLogger: Logger = Logger.getLogger(TaoApplication::class.java.name)

/** Upper bound on waiting for the close requests of a system quit to recompose. */
private const val QUIT_SETTLE_TIMEOUT_MS = 500L

@OptIn(ExperimentalFoundationApi::class)
private fun runTaoComposeLoop(
    exitProcessOnExit: Boolean,
    content: @Composable ApplicationScope.() -> Unit,
) {
    TaoApplication.run { app ->
        ensureSkikoComposeBackend()
        val scope = ComposableApplicationScope(app)
        // CoroutineScope pinned to the Tao main thread. Every `launch` posts
        // the block via TaoMainDispatcher, which queues onto the Tao event
        // loop and runs at the next `MainEventsCleared` pump tick.
        // Route unhandled coroutine failures — recomposition, LaunchedEffects,
        // the initial setContent — into the #622 fatal path. Without this they
        // fall to the thread's default handler (stderr only), the shared Job
        // cancels the composition coroutine whose `finally` exits the loop, and
        // the process would end with code 0 as if the user had quit normally.
        val coroutineScope =
            CoroutineScope(
                TaoMainDispatcher + TaoFrameClock + Job() + TaoFatalCoroutineExceptionHandler,
            )

        // Snapshot apply observer: forwards state writes from any thread back
        // to the main thread so the Recomposer wakes up. Mirrors CMP's
        // internal `GlobalSnapshotManager.ensureStarted()`.
        startGlobalSnapshotManager(coroutineScope)
        val recomposer = Recomposer(coroutineScope.coroutineContext)
        val composition = Composition(NoOpApplier, recomposer)

        coroutineScope.launch { recomposer.runRecomposeAndApplyChanges() }

        // A quit completes through exitApplication (composition disposed first),
        // and is judged only once the close requests' state writes have been
        // recomposed — a window that accepted has been disposed by then.
        // ponytail: the timeout is a liveness guard only — a recomposer that never
        // reports Idle would otherwise leave isQuitting stuck and swallow every later quit.
        app.quitExit = scope::exitApplication
        // Windows session end (#751): the process may be killed once WM_ENDSESSION
        // returns, so the composition is disposed right there — onDispose /
        // DisposableEffect cleanup runs — and the process exits as a normal quit
        // would, shutdown hooks included. With exitProcessOnExit = false the
        // caller never gets control back: Windows ends the process first.
        app.sessionEndTeardown = {
            scope.exitApplication()
            composition.dispose()
        }
        app.sessionEndExit = { if (exitProcessOnExit) exitProcess(0) }
        app.afterQuitRequests = { then ->
            coroutineScope.launch {
                Snapshot.sendApplyNotifications()
                withTimeoutOrNull(QUIT_SETTLE_TIMEOUT_MS) {
                    recomposer.currentState.first { it == Recomposer.State.Idle || it <= Recomposer.State.ShuttingDown }
                }
                then()
            }
        }

        coroutineScope.launch {
            try {
                composition.setContent {
                    ProvideApplicationRootLocals {
                        if (scope.isOpen) scope.content()
                    }
                }
                // Suspend until exitApplication() flips isOpen → false. A busy
                // `while (scope.isOpen) yield()` here re-dispatches this coroutine
                // onto TaoMainDispatcher every frame, so the pump queue is never
                // empty and the event loop spins (runaway re-dispatch). snapshotFlow
                // observes the snapshot-state write and resumes exactly once.
                snapshotFlow { scope.isOpen }.first { !it }
                recomposer.close()
                recomposer.join()
            } finally {
                composition.dispose()
                app.exit()
            }
        }
        // Return → Tao event loop continues. Pumps fire MAIN_EVENTS_CLEARED
        // and the Compose machinery resumes between platform events.
    }
}

/**
 * Frame clock that yields control back to the dispatcher between frames so
 * Tao events can be pumped. Mirrors Compose Desktop's `YieldFrameClock`.
 */
private object TaoFrameClock : MonotonicFrameClock {
    override suspend fun <R> withFrameNanos(onFrame: (frameTimeNanos: Long) -> R): R {
        kotlinx.coroutines.yield()
        return onFrame(System.nanoTime())
    }
}

private val snapshotStarted = AtomicBoolean(false)

private fun startGlobalSnapshotManager(scope: CoroutineScope) {
    if (!snapshotStarted.compareAndSet(false, true)) return
    val channel = Channel<Unit>(1)
    val sent = AtomicBoolean(false)
    scope.launch {
        channel.consumeAsFlow().collect {
            sent.set(false)
            Snapshot.sendApplyNotifications()
        }
    }
    Snapshot.registerGlobalWriteObserver {
        if (sent.compareAndSet(false, true)) {
            channel.trySend(Unit)
        }
    }
}

/**
 * Root-level defaults for locals that Compose APIs may consult before any
 * window scene is mounted (e.g. compose-resources `Font(…)` reads
 * `LocalDensity.current` via `rememberEnvironment`). Mirrors Compose Desktop's
 * AWT `application { }` (`LayoutConfiguration.desktop.kt`); per-window scenes
 * override them with their own values.
 *
 * `LocalGraphicsResourceCache` (Compose 1.13) defaults to `LocalOwner`'s cache,
 * and the application composition has no Owner: without the `null` default,
 * `rememberVectorPainter` at application scope (window / tray icons) throws.
 */
@Composable
internal fun ProvideApplicationRootLocals(content: @Composable () -> Unit) {
    CompositionLocalProvider(
        LocalDensity provides GlobalDensity,
        LocalLayoutDirection provides GlobalLayoutDirection,
        TaoGraphicsResourceCacheAccess.localGraphicsResourceCache() providesDefault null,
        content = content,
    )
}

internal object NoOpApplier : Applier<Unit> {
    override val current: Unit = Unit

    override fun down(node: Unit) = Unit

    override fun up() = Unit

    override fun insertTopDown(
        index: Int,
        instance: Unit,
    ) = Unit

    override fun insertBottomUp(
        index: Int,
        instance: Unit,
    ) = Unit

    override fun remove(
        index: Int,
        count: Int,
    ) = Unit

    override fun move(
        from: Int,
        to: Int,
        count: Int,
    ) = Unit

    override fun clear() = Unit

    override fun onEndChanges() = Unit
}
