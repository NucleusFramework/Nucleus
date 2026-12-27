package dev.nucleusframework.document.internal

import dev.nucleusframework.document.PdfDocumentMetadata
import dev.nucleusframework.document.PdfWriterOptions
import kotlin.math.pow

/** The metadata packet (XMP): the document's own words again, and the standards it claims. */
internal object Xmp {
    const val PRODUCER = "Nucleus"

    fun packet(
        metadata: PdfDocumentMetadata,
        options: PdfWriterOptions,
    ): ByteArray {
        val out = StringBuilder()
        out.append("<?xpacket begin=\"\uFEFF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n")
        out.append(
            "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">" +
                "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n",
        )
        out.append("<rdf:Description rdf:about=\"\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\"")
        out.append(" xmlns:pdf=\"http://ns.adobe.com/pdf/1.3/\" xmlns:xmp=\"http://ns.adobe.com/xap/1.0/\"")
        out.append(
            " xmlns:pdfaid=\"http://www.aiim.org/pdfa/ns/id/\" xmlns:pdfuaid=\"http://www.aiim.org/pdfua/ns/id/\">\n",
        )
        metadata.title?.let {
            out.append(
                "<dc:title><rdf:Alt><rdf:li xml:lang=\"x-default\">${escape(it)}</rdf:li></rdf:Alt></dc:title>\n",
            )
        }
        metadata.author?.let {
            out.append(
                "<dc:creator><rdf:Seq><rdf:li>${escape(it)}</rdf:li></rdf:Seq></dc:creator>\n",
            )
        }
        metadata.subject?.let {
            out.append(
                "<dc:description><rdf:Alt><rdf:li xml:lang=\"x-default\">${escape(
                    it,
                )}</rdf:li></rdf:Alt></dc:description>\n",
            )
        }
        metadata.rights?.let {
            out.append(
                "<dc:rights><rdf:Alt><rdf:li xml:lang=\"x-default\">${escape(it)}</rdf:li></rdf:Alt></dc:rights>\n",
            )
        }
        metadata.language?.let {
            out.append(
                "<dc:language><rdf:Bag><rdf:li>${escape(it)}</rdf:li></rdf:Bag></dc:language>\n",
            )
        }
        if (metadata.keywords.isNotEmpty()) {
            out.append("<pdf:Keywords>${escape(metadata.keywords.joinToString(", "))}</pdf:Keywords>\n")
        }
        out.append("<pdf:Producer>$PRODUCER</pdf:Producer>\n")
        metadata.creator?.let { out.append("<xmp:CreatorTool>${escape(it)}</xmp:CreatorTool>\n") }
        metadata.creationDate?.let {
            out.append("<xmp:CreateDate>${it.iso}</xmp:CreateDate><xmp:ModifyDate>${it.iso}</xmp:ModifyDate>\n")
        }
        options.conformance?.let {
            out.append("<pdfaid:part>${it.part}</pdfaid:part><pdfaid:conformance>${it.level}</pdfaid:conformance>\n")
        }
        if (options.universalAccessibility) {
            out.append("<pdfuaid:part>1</pdfuaid:part>\n")
            if (options.conformance != null) out.append(ACCESSIBILITY_SCHEMA)
        }
        out.append("</rdf:Description></rdf:RDF></x:xmpmeta>\n<?xpacket end=\"r\"?>")
        return out.toString().encodeToByteArray()
    }

    /** PDF/A knows nothing of PDF/UA's property: it must be described in the file. */
    private const val ACCESSIBILITY_SCHEMA =
        "<pdfaExtension:schemas xmlns:pdfaExtension=\"http://www.aiim.org/pdfa/ns/extension/\"" +
            " xmlns:pdfaSchema=\"http://www.aiim.org/pdfa/ns/schema#\"" +
            " xmlns:pdfaProperty=\"http://www.aiim.org/pdfa/ns/property#\">" +
            "<rdf:Bag><rdf:li rdf:parseType=\"Resource\"><pdfaSchema:schema>PDF/UA identification</pdfaSchema:schema>" +
            "<pdfaSchema:namespaceURI>http://www.aiim.org/pdfua/ns/id/</pdfaSchema:namespaceURI>" +
            "<pdfaSchema:prefix>pdfuaid</pdfaSchema:prefix>" +
            "<pdfaSchema:property><rdf:Seq><rdf:li rdf:parseType=\"Resource\">" +
            "<pdfaProperty:name>part</pdfaProperty:name><pdfaProperty:valueType>Integer</pdfaProperty:valueType>" +
            "<pdfaProperty:category>internal</pdfaProperty:category>" +
            "<pdfaProperty:description>Part of ISO 14289 the file follows</pdfaProperty:description>" +
            "</rdf:li></rdf:Seq></pdfaSchema:property></rdf:li></rdf:Bag></pdfaExtension:schemas>\n"

    private fun escape(text: String): String {
        val out = StringBuilder(text.length)
        for (c in text.wellFormed()) {
            when {
                c == '&' -> out.append("&amp;")
                c == '<' -> out.append("&lt;")
                c == '>' -> out.append("&gt;")
                // XML has no way to write these
                c < ' ' && c != '\t' && c != '\n' || c == '\uFFFE' || c == '\uFFFF' -> out.append('\uFFFD')
                else -> out.append(c)
            }
        }
        return out.toString()
    }
}

/** The sRGB color space as an ICC version 2 profile, which PDF/A wants inside the file. */
@Suppress("MagicNumber") // The profile's layout, and sRGB's constants (IEC 61966-2-1).
internal object SrgbProfile {
    val bytes: ByteArray by lazy(::build)

    private fun build(): ByteArray {
        val curve = Bytes().ascii("curv").u32(0).u32(CURVE)
        for (i in 0 until CURVE) {
            val v = i / (CURVE - 1.0)
            val linear = if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
            curve.u16((linear * 65535 + 0.5).toInt())
        }
        val tags =
            listOf(
                "desc" to description(),
                "cprt" to
                    Bytes()
                        .ascii("text")
                        .u32(0)
                        .ascii("No copyright, use freely")
                        .byte(0),
                "wtpt" to xyz(0xF6D6, 0x10000, 0xD32D),
                "rXYZ" to xyz(0x6FA2, 0x38F5, 0x0390),
                "gXYZ" to xyz(0x6299, 0xB785, 0x18DA),
                "bXYZ" to xyz(0x24A0, 0x0F84, 0xB6CF),
                "rTRC" to curve,
                "gTRC" to curve,
                "bTRC" to curve,
            )
        val table = Bytes().u32(tags.size)
        val data = Bytes()
        val start = 128 + 4 + 12 * tags.size
        val places = HashMap<Bytes, Int>()
        for ((name, content) in tags) {
            val at = places.getOrPut(content) { (start + data.size).also { data.bytes(content).align4() } }
            table.ascii(name).u32(at).u32(content.size)
        }
        val out = Bytes()
        out
            .u32(start + data.size)
            .u32(0)
            .u32(0x02100000)
            .ascii("mntrRGB XYZ ")
        out
            .u16(2000)
            .u16(1)
            .u16(1)
            .u16(0)
            .u16(0)
            .u16(0)
        out
            .ascii("acsp")
            .u32(0)
            .u32(0)
            .u32(0)
            .u32(0)
            .u32(0)
            .u32(0)
            .u32(0)
        out.u32(0xF6D6).u32(0x10000).u32(0xD32D) // The D50 illuminant
        while (out.size < 128) out.byte(0)
        return out.bytes(table).bytes(data).toByteArray()
    }

    private fun description(): Bytes {
        val name = "sRGB IEC61966-2.1"
        val out =
            Bytes()
                .ascii("desc")
                .u32(0)
                .u32(name.length + 1)
                .ascii(name)
                .byte(0)
        // No Unicode nor Macintosh name
        return out
            .u32(0)
            .u32(0)
            .u16(0)
            .byte(0)
            .also { b -> repeat(67) { b.byte(0) } }
    }

    private fun xyz(
        x: Int,
        y: Int,
        z: Int,
    ): Bytes =
        Bytes()
            .ascii("XYZ ")
            .u32(0)
            .u32(x)
            .u32(y)
            .u32(z)

    private const val CURVE = 1024
}
