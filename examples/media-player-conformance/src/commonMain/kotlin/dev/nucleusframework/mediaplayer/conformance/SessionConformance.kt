package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.DefaultVideoPlayerState
import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.session.MediaSessionBinding
import dev.nucleusframework.mediaplayer.session.PlatformMediaSession
import dev.nucleusframework.mediaplayer.session.SessionCommand
import dev.nucleusframework.mediaplayer.session.SessionState
import kotlin.concurrent.Volatile

/**
 * The system media session: what a player shows there and the commands that come back, through a
 * recording session (the same everywhere), then through the platform's own where a test can drive
 * it ([ConformanceHost.systemSession]).
 */
internal val sessionScenarios: List<PlayerConformance.Scenario> =
    listOf(
        PlayerConformance.Scenario("session-binding") { sessionBinding() },
        PlayerConformance.Scenario("session-system") { sessionSystem() },
    )

/** The platform's session as the system sees it, for [ConformanceHost.systemSession]. */
interface SystemSessionProbe {
    /** The title, whether it plays, as the system's controls show them; null before any. */
    suspend fun shown(): Pair<String?, Boolean>?

    /** Sends [command] as the system's controls would. */
    suspend fun send(command: SessionCommand)
}

private class RecordingSession : PlatformMediaSession {
    @Volatile var last: SessionState? = null

    @Volatile var commands: ((SessionCommand) -> Unit)? = null

    override fun update(state: SessionState) {
        last = state
    }

    override fun start(onCommand: (SessionCommand) -> Unit) {
        commands = onCommand
    }

    override fun release() {
        commands = null
    }
}

private suspend fun Conformance.sessionBinding() {
    val p = player()
    val playback = (p as? DefaultVideoPlayerState)?.playback ?: return skip("not a DefaultVideoPlayerState")
    val session = RecordingSession()
    val binding = MediaSessionBinding(playback, session)
    try {
        p.setPlaylist(
            listOf(
                MediaItem(host.fixtureUri("long-60s.mp4"), title = "First", artist = "Nucleus"),
                MediaItem(host.fixtureUri("colors-6s.mp4"), title = "Second"),
            ),
        )
        awaitTrue(OPEN_TIMEOUT_MS, "the session shows the item playing (${session.last})") {
            session.last?.let {
                it.title == "First" &&
                    it.artist == "Nucleus" &&
                    it.playing &&
                    it.durationMs in 59_000..61_000
            } ==
                true
        }
        check(
            session.last?.hasNext == true && session.last?.hasPrevious == false,
        ) { "next / previous: ${session.last}" }
        val send = session.commands ?: return check(false) { "the binding started no session" }
        send(SessionCommand.Pause)
        awaitTrue(
            PAUSE_TIMEOUT_MS,
            "a Pause from the session pauses",
        ) { !p.isPlaying && session.last?.playing == false }
        send(SessionCommand.SeekTo(20_000))
        awaitTrue(SEEK_TIMEOUT_MS, "a SeekTo from the session lands exactly") { exactly(p.currentTime, 20.0) }
        awaitTrue(SEEK_TIMEOUT_MS, "the session shows the position") { session.last?.positionMs == 20_000L }
        send(SessionCommand.Play)
        expectAdvancing(p, "a Play from the session")
        send(SessionCommand.Next)
        awaitTrue(OPEN_TIMEOUT_MS, "a Next from the session goes to the next item") {
            p.currentIndex == 1 && session.last?.title == "Second"
        }
        check(session.last?.hasPrevious == true) { "the second item has a previous one: ${session.last}" }
    } finally {
        binding.close()
    }
    check(session.commands == null) { "closing the binding releases the session" }
}

private suspend fun Conformance.sessionSystem() {
    val p = player()
    val playback = (p as? DefaultVideoPlayerState)?.playback ?: return skip("not a DefaultVideoPlayerState")
    val binding = MediaSessionBinding(playback)
    try {
        val probe = host.systemSession() ?: return skip("no probe of the system session here")
        p.setPlaylist(listOf(MediaItem(host.fixtureUri("long-60s.mp4"), title = "System")))
        awaitTrue(OPEN_TIMEOUT_MS, "the system shows the item playing (${probe.shown()})") {
            probe.shown() ==
                ("System" to true)
        }
        probe.send(SessionCommand.Pause)
        awaitTrue(PAUSE_TIMEOUT_MS, "the system's Pause pauses the player") { !p.isPlaying }
        awaitTrue(PAUSE_TIMEOUT_MS, "the system shows it paused") { probe.shown()?.second == false }
        probe.send(SessionCommand.Play)
        expectAdvancing(p, "the system's Play")
    } finally {
        binding.close()
    }
}
