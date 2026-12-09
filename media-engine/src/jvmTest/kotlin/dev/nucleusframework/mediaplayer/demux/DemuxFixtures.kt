package dev.nucleusframework.mediaplayer.demux

import java.io.File

/** The shared media fixtures (`media-player/fixtures/`), read whole into memory for the demuxer tests. */
internal object DemuxFixtures {
    private val dir: File =
        generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "media-player/fixtures") }
            .first { it.isDirectory }

    fun bytes(name: String): ByteArray = File(dir, name).readBytes()

    fun source(name: String): RandomAccessSource = ByteArraySource(bytes(name))

    /** Every sample of [name], in file order. */
    fun samples(name: String): Pair<Demuxer, List<DemuxedSample>> {
        val demuxer = checkNotNull(Demuxer.create(source(name))) { "$name: no extractor recognises it" }
        demuxer.prepare()
        val samples = generateSequence { demuxer.readSample() }.toList()
        return demuxer to samples
    }
}
