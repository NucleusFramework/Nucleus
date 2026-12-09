package dev.nucleusframework.mediaplayer.demux.mkv

import dev.nucleusframework.mediaplayer.demux.Extractor
import dev.nucleusframework.mediaplayer.demux.ExtractorInput
import dev.nucleusframework.mediaplayer.demux.ExtractorOutput
import dev.nucleusframework.mediaplayer.demux.PositionHolder

// Placeholder until the Media3 port lands: recognises nothing.
internal class MatroskaExtractor : Extractor {
    override fun sniff(input: ExtractorInput): Boolean = false

    override fun init(output: ExtractorOutput) = Unit

    override fun read(
        input: ExtractorInput,
        seekPosition: PositionHolder,
    ): Int = Extractor.RESULT_END_OF_INPUT

    override fun seek(
        position: Long,
        timeUs: Long,
    ) = Unit
}
