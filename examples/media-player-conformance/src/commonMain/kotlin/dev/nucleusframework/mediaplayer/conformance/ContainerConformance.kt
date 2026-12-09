package dev.nucleusframework.mediaplayer.conformance

/**
 * The core scenarios again on the containers the OS players refuse (Matroska / WebM, Ogg, FLV),
 * which Apple platforms play through the demuxed engine: the same checks and expected values, the
 * fixtures remuxed (`gen_containers.sh`, same streams, same frames) in place of the MP4 ones.
 */
private class Container(
    val prefix: String,
    val remap: Map<String, String>,
    val scenarios: List<String>,
)

private fun remuxed(
    extension: String,
    vararg names: String,
): Map<String, String> = names.associate { "$it.mp4" to "$it.$extension" }

private val CONTAINERS =
    listOf(
        Container(
            prefix = "mkv",
            remap =
                remuxed("mkv", "colors-6s", "long-60s", "video-only-3s", "portrait-2s", "corrupt", "does-not-exist") +
                    ("audio-only-3s.m4a" to "audio-only-3s.mka"),
            scenarios =
                listOf(
                    "open-plays",
                    "open-paused-shows-first-frame",
                    "seek-paused-frame-exact",
                    "seek-storm-frame-exact",
                    "seek-playing",
                    "pause-freezes-position",
                    "play-pause-latency",
                    "end-stops-once",
                    "loop-restarts",
                    "rate",
                    "clock-drift",
                    "audio-only",
                    "portrait",
                    "missing-file",
                    "corrupt-file",
                    "reopen-replaces",
                    "stop-rewinds",
                    "restart-after-end",
                    "dispose-while-loading",
                    "dispose-while-playing",
                    "long-seek-frame-exact",
                    "recover-after-error",
                    "position-cadence",
                    "audio-format-aac",
                ),
        ),
        Container(
            prefix = "flv",
            remap = remuxed("flv", "colors-6s", "long-60s", "video-only-3s", "portrait-2s"),
            scenarios =
                listOf(
                    "open-plays",
                    "open-paused-shows-first-frame",
                    "seek-paused-frame-exact",
                    "seek-playing",
                    "end-stops-once",
                    "loop-restarts",
                    "portrait",
                    "long-seek-frame-exact",
                ),
        ),
        Container(
            prefix = "webm",
            remap = remuxed("webm", "colors-6s"),
            scenarios = listOf("open-plays", "open-paused-shows-first-frame", "seek-paused-frame-exact", "stop-rewinds"),
        ),
        Container(
            prefix = "ogg",
            remap = mapOf("tone-4s.mp3" to "tone-4s.opus", "tone-4s.flac" to "tone-4s.oga"),
            scenarios = listOf("audio-format-mp3", "audio-format-flac"),
        ),
    )

/** `<container>-<scenario>` for each scenario of [base] a container runs; Ogg's audio ones are named after their codec. */
internal fun containerScenarios(base: List<PlayerConformance.Scenario>): List<PlayerConformance.Scenario> =
    CONTAINERS.flatMap { container ->
        container.scenarios.map { name ->
            val scenario = base.first { it.name == name }
            val renamed =
                when (name) {
                    "audio-format-mp3" -> "audio-format-opus"
                    "audio-format-flac" -> "audio-format-flac"
                    else -> name
                }
            PlayerConformance.Scenario("${container.prefix}-$renamed") { inContainer(container.remap) { scenario.run(this) } }
        }
    }

/** [runner] with the fixtures of [remap] swapped for their remuxed copies. */
internal class RemappedHost(
    private val runner: ConformanceHost,
    private val remap: Map<String, String>,
) : ConformanceHost by runner {
    override fun fixtureUri(fixture: String): String = runner.fixtureUri(remap[fixture] ?: fixture)

    override fun httpFixtureUri(fixture: String): String? = runner.httpFixtureUri(remap[fixture] ?: fixture)
}
