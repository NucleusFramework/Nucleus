package dev.nucleusframework.mediaplayer.offline

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdaptiveManifestsTest {
    @Test
    fun readsXml() {
        val source =
            """
            <?xml version="1.0"?>
            <!-- a comment <with> markup -->
            <mpd:MPD xmlns:mpd="urn:x" a='1 &amp; 2' xlink:href="r"><BaseURL> http://h/a?x=1&amp;y=2 </BaseURL>
              <E/><F g="&#x41;&#66;&lt;"><![CDATA[<raw>]]></F>
            </mpd:MPD>
            """.trimIndent()
        val root = parseXml(source)
        assertEquals("MPD", root.name)
        assertEquals("1 & 2", root["a"])
        assertEquals("r", root["href"])
        assertEquals(listOf("BaseURL", "E", "F"), root.children.map { it.name })
        val base = root.child("BaseURL")!!
        assertEquals("http://h/a?x=1&y=2", base.text.trim())
        assertEquals("http://h/a?x=1&amp;y=2", source.substring(base.textSpan!!))
        assertEquals("AB<", root.child("F")!!["g"])
        assertEquals("<raw>", root.child("F")!!.text)
        assertNull(root.child("F")!!.textSpan)
        assertEquals("1 &amp; 2", source.substring(root.attributeSpans.getValue("a")))
        assertFailsWith<IllegalArgumentException> { parseXml("<a><b></a>") }
        assertFailsWith<IllegalArgumentException> { parseXml("<a>") }
    }

    @Test
    fun parsesDurationsAndTemplates() {
        assertEquals(6.0, parseIsoDuration("PT6S"))
        assertEquals(3_723.5, parseIsoDuration("PT1H2M3.5S"))
        assertEquals(90_000.0, parseIsoDuration("P1DT1H"))
        assertNull(parseIsoDuration("6s"))
        assertEquals(
            "v1-00042-90000-800.m4s\$x",
            expandTemplate(
                "\$RepresentationID\$-\$Number%05d\$-\$Time\$-\$Bandwidth\$.m4s\$\$x",
                "v1",
                42,
                90_000,
                800,
            ),
        )
        assertFailsWith<IllegalArgumentException> { expandTemplate("\$SubNumber\$", "v", 1, 0, 0) }
    }

    @Test
    fun readsASegmentList() {
        // The conformance fixture's form: an initialization and the segments, per representation.
        val mpd =
            """
            <MPD type="static" mediaPresentationDuration="PT6S"><Period>
              <AdaptationSet><Representation id="v" bandwidth="1">
                <SegmentList timescale="30000" duration="60000">
                  <Initialization sourceURL="v-init.mp4"/><SegmentURL media="v-0.m4s"/><SegmentURL media="v-1.m4s"/>
                </SegmentList>
              </Representation></AdaptationSet>
              <AdaptationSet lang="en"><BaseURL>audio/</BaseURL><Representation id="a" bandwidth="1">
                <SegmentList><Initialization sourceURL="a-init.mp4"/><SegmentURL media="a-0.m4s"/></SegmentList>
              </Representation></AdaptationSet>
            </Period></MPD>
            """.trimIndent()
        assertEquals(
            listOf("v-init.mp4", "v-0.m4s", "v-1.m4s", "audio/a-init.mp4", "audio/a-0.m4s").map { "https://h/d/$it" },
            DashManifests.read(mpd, "https://h/d/m.mpd").resources,
        )
    }

    @Test
    fun readsATemplateWithATimeline() {
        // Inherited template attributes, a negative repeat up to the next entry, the period's end.
        val mpd =
            """
            <MPD type="static" mediaPresentationDuration="PT10S"><Period>
              <AdaptationSet>
                <SegmentTemplate timescale="1000" startNumber="0" initialization="${'$'}RepresentationID${'$'}/init.mp4"
                    media="${'$'}RepresentationID${'$'}/${'$'}Time${'$'}-${'$'}Number${'$'}.m4s">
                  <SegmentTimeline><S t="0" d="2000" r="-1"/><S t="4000" d="3000"/><S d="1500" r="-1"/></SegmentTimeline>
                </SegmentTemplate>
                <Representation id="lo" bandwidth="100"/>
                <Representation id="hi" bandwidth="200"><SegmentTemplate initialization="hi-init.mp4"/></Representation>
              </AdaptationSet>
            </Period></MPD>
            """.trimIndent()
        val resources = DashManifests.read(mpd, "https://h/m.mpd").resources
        assertEquals(
            listOf(
                "lo/init.mp4",
                "lo/0-0.m4s",
                "lo/2000-1.m4s",
                "lo/4000-2.m4s",
                "lo/7000-3.m4s",
                "lo/8500-4.m4s",
                "hi-init.mp4",
            ).map { "https://h/$it" },
            resources.take(7),
        )
        assertEquals("https://h/hi/8500-4.m4s", resources.last())
    }

    @Test
    fun readsATemplateByDurationAndASegmentBase() {
        val mpd =
            """
            <MPD type="static"><BaseURL>https://cdn/x/</BaseURL>
              <Period duration="PT5S"><AdaptationSet>
                <Representation id="v" bandwidth="800">
                  <SegmentTemplate media="s-${'$'}Bandwidth${'$'}-${'$'}Number%03d${'$'}.m4s" duration="2" endNumber="2"/>
                </Representation>
                <Representation id="w" bandwidth="1"><SegmentTemplate media="w-${'$'}Number${'$'}.m4s" duration="2"/></Representation>
              </AdaptationSet></Period>
              <Period duration="PT4S"><AdaptationSet>
                <Representation id="f"><BaseURL>file.mp4</BaseURL><SegmentBase indexRange="0-99"><Initialization range="0-9"/></SegmentBase></Representation>
                <Representation id="t"><BaseURL>/subs/en.vtt</BaseURL></Representation>
              </AdaptationSet></Period>
            </MPD>
            """.trimIndent()
        assertEquals(
            listOf(
                "x/s-800-001.m4s",
                "x/s-800-002.m4s",
                "x/w-1.m4s",
                "x/w-2.m4s",
                "x/w-3.m4s",
                "x/file.mp4",
                "subs/en.vtt",
            ).map { "https://cdn/$it" },
            DashManifests.read(mpd, "https://h/m.mpd").resources,
        )
    }

    @Test
    fun refusesLiveAndBrokenManifests() {
        assertFailsWith<IllegalArgumentException> {
            DashManifests.read("<MPD type=\"dynamic\"><Period/></MPD>", "https://h/m.mpd")
        }
        assertFailsWith<IllegalArgumentException> {
            DashManifests.read(
                "<MPD><Period><AdaptationSet><Representation><SegmentTemplate media=\"x\" duration=\"2\"/>" +
                    "</Representation></AdaptationSet></Period></MPD>",
                "https://h/m.mpd",
            )
        }
        assertFailsWith<IllegalArgumentException> { DashManifests.read("<html/>", "https://h/m.mpd") }
        assertFailsWith<IllegalArgumentException> {
            SmoothManifests.read("<SmoothStreamingMedia IsLive=\"TRUE\"/>", "https://h/a.ism/Manifest")
        }
    }

    @Test
    fun readsASmoothManifest() {
        val manifest =
            """
            <SmoothStreamingMedia MajorVersion="2" TimeScale="10000000">
              <StreamIndex Type="video" Url="QualityLevels({bitrate})/Fragments(video={start time})">
                <QualityLevel Bitrate="600"/><QualityLevel Bitrate="900"/>
                <c t="0" d="20"/><c d="20" r="2"/>
              </StreamIndex>
              <StreamIndex Type="audio" Url="QualityLevels({Bitrate},{CustomAttributes})/Fragments(audio={start_time})">
                <QualityLevel Bitrate="128"><CustomAttributes><Attribute Name="hq" Value="1"/></CustomAttributes></QualityLevel>
                <c d="30"/><c d="30"/>
              </StreamIndex>
            </SmoothStreamingMedia>
            """.trimIndent()
        val base = "https://h/a.ism/"
        assertEquals(
            listOf(0, 20, 40).map { "${base}QualityLevels(600)/Fragments(video=$it)" } +
                listOf(0, 20, 40).map { "${base}QualityLevels(900)/Fragments(video=$it)" } +
                listOf(0, 30).map { "${base}QualityLevels(128,hq=1)/Fragments(audio=$it)" },
            SmoothManifests.read(manifest, "https://h/a.ism/Manifest").resources,
        )
        assertTrue(isSmoothManifest("https://h/a.ism/Manifest") && isSmoothManifest("/f/a.isml"))
        assertTrue(isDashManifest("https://h/x.MPD?t=1") && !isDashManifest("https://h/x.m3u8"))
    }

    @Test
    fun namesMirrorTheUrls() {
        assertEquals("s/h_8080/a/b.mpd", storedNameOf("http://H:8080/a/b.mpd#frag"))
        assertEquals("s/_/fixtures/dash.mpd", storedNameOf("/fixtures/dash.mpd"))
        assertEquals(
            "s/h/a.ism/QualityLevels(1)/Fragments(video=0)",
            storedNameOf("https://h/a.ism/QualityLevels(1)/Fragments(video=0)"),
        )
        assertEquals("s/h/s%20%C3%A9.m4s%3Ft=a%2Fb%3Fc", storedNameOf("https://h/s é.m4s?t=a/b?c"))
        assertEquals("s/h/dir/_", storedNameOf("https://h/dir/"))
        assertEquals(storedNameOf("https://h/s.m4s?t=1"), foldQuery("s/h/s.m4s", "t=1"))
    }

    @Test
    fun rewritesOnlyWhatARelativePathDoesNotCover() {
        val mpd =
            """
            <MPD><BaseURL>https://cdn/v/</BaseURL><Period><AdaptationSet>
              <Representation id="a"><SegmentList><Initialization sourceURL="/i.mp4?k=1&amp;j=2"/><SegmentURL media="rel.m4s"/></SegmentList></Representation>
              <Representation id="b"><SegmentTemplate media="//other/${'$'}Number${'$'}.m4s" duration="1"/></Representation>
            </AdaptationSet></Period></MPD>
            """.trimIndent()
        val rewritten = rewriteManifest(mpd, "https://h/m.mpd", "/id/")
        assertTrue("<BaseURL>/id/s/cdn/v/_</BaseURL>" in rewritten, rewritten)
        assertTrue("sourceURL=\"/id/s/cdn/i.mp4%3Fk=1&amp;j=2\"" in rewritten, rewritten)
        assertTrue(
            "media=\"rel.m4s\"" in rewritten && "media=\"/id/s/other/${'$'}Number${'$'}.m4s\"" in rewritten,
            rewritten,
        )
        // The rewritten base still resolves a relative segment to the name it was stored under.
        assertEquals("/id/" + storedNameOf("https://cdn/v/rel.m4s"), resolveUrl("/id/s/cdn/v/_", "rel.m4s"))
        val smooth =
            "<SmoothStreamingMedia><StreamIndex Url=\"QualityLevels({bitrate})/F({start time})\"/>" +
                "</SmoothStreamingMedia>"
        assertEquals(smooth, rewriteManifest(smooth, "https://h/a.ism/Manifest", "/id/"))
    }

    @Test
    fun storesADashStreamUnderMirroredNames() =
        runTest {
            val mpd =
                """
                <MPD type="static" mediaPresentationDuration="PT4S"><BaseURL>https://cdn/v/</BaseURL><Period><AdaptationSet>
                  <Representation id="a" bandwidth="1"><SegmentTemplate media="${'$'}Number${'$'}.m4s?tok=1" duration="2"/></Representation>
                </AdaptationSet></Period></MPD>
                """.trimIndent()
            val saved = mutableMapOf<String, String>()
            val store =
                object : OfflineStore {
                    override val root = "/id/"

                    override suspend fun fetchText(
                        url: String,
                        headers: Map<String, String>,
                    ) = if (url == "https://h/d/m.mpd") mpd else error("no $url")

                    override suspend fun save(
                        url: String,
                        headers: Map<String, String>,
                        name: String,
                        onBytes: (Long) -> Unit,
                    ): Long {
                        saved[name] = url
                        return 5
                    }

                    override suspend fun saveText(
                        name: String,
                        text: String,
                    ) {
                        saved[name] = text
                    }
                }
            var progress = 0L
            val entry = downloadMedia("https://h/d/m.mpd", emptyMap(), store) { progress = it }
            assertEquals("s/h/d/m.mpd", entry)
            assertEquals("https://cdn/v/1.m4s?tok=1", saved["s/cdn/v/1.m4s%3Ftok=1"])
            assertEquals("https://cdn/v/2.m4s?tok=1", saved["s/cdn/v/2.m4s%3Ftok=1"])
            assertEquals(10, progress)
            assertTrue("<BaseURL>/id/s/cdn/v/_</BaseURL>" in saved.getValue(entry), saved.getValue(entry))
            assertEquals(3, saved.size)
        }
}
