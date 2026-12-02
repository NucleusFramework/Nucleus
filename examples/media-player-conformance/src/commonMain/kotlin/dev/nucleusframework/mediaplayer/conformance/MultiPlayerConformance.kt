package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.InitialPlayerState
import kotlinx.coroutines.delay

/**
 * Several players at once, each on its own surface: paused on different frames of `long-60s.mp4`,
 * each shows its own; played together, each advances from its own position; paused alone, one
 * stops while the others play on.
 */
internal val multiPlayerScenarios: List<PlayerConformance.Scenario> =
    listOf(PlayerConformance.Scenario("multi-players") { multiPlayers() })

private const val PLAYERS = 6
private const val SPACING_S = 7.0
private const val OFFSET_S = 0.5
private const val PLAY_MS = 2_000L

private fun startOf(i: Int): Double = i * SPACING_S + OFFSET_S

private suspend fun Conformance.multiPlayers() {
    val players = List(PLAYERS) { opened("long-60s.mp4", InitialPlayerState.PAUSE) }
    players.forEachIndexed { i, p -> p.seekTo(sliderFor(p, startOf(i))) }
    players.forEachIndexed { i, p ->
        expectFrame(p, frameAt(startOf(i)), "player $i shows its own frame")
        check(exactly(p.currentTime, startOf(i))) { "player $i is at ${ms(startOf(i))}, reports ${ms(p.currentTime)}" }
    }
    players.forEach { it.play() }
    delay(PLAY_MS)
    players.forEachIndexed { i, p ->
        check(p.isPlaying && p.error == null) { "player $i plays (error=${p.error})" }
        check(p.currentTime > startOf(i) + 1.0 && p.currentTime < startOf(i) + SPACING_S) {
            "player $i plays on from its own position ${ms(startOf(i))}, at ${ms(p.currentTime)}"
        }
        // The picture follows that player's own position, not another's.
        frame(p)?.let { f ->
            check(f in frameAt(startOf(i))..frameAt(startOf(i) + SPACING_S)) { "player $i shows frame $f" }
        }
    }
    // One paused: it stops, the others play on.
    val paused = players.first()
    paused.pause()
    // Paused, the position settles on the start of the frame on screen first.
    delay(SETTLE_MS)
    expectStill(paused, "the paused player")
    players.drop(1).forEachIndexed { i, p -> expectAdvancing(p, "player ${i + 1} beside a paused one") }
    metrics += "players=$PLAYERS positions=" + players.joinToString { ms(it.currentTime) }
}
