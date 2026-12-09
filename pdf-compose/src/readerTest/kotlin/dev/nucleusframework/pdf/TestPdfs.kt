package dev.nucleusframework.pdf

/**
 * PDFs built in memory, with exact xref offsets. Every page of [ColoredPdf] is filled with a
 * color derived from (document, page) and carries a text naming both, so a rendered pixel or an
 * extracted string tells which document and page answered: the torture oracles come from the
 * document's content, never from the library's own state.
 */
internal object PdfWriter {
    /** One page: its media box, its content stream, extra page-dictionary entries. */
    class Page(
        val width: Int,
        val height: Int,
        val content: String,
        val extra: String = "",
        val mediaBox: String = "[0 0 $width $height]",
        val resources: String = "<< /Font << /F1 3 0 R >> >>",
    )

    /**
     * Writes [pages] with Helvetica as /F1, [annotations] as extra objects referenced by the
     * pages' `extra` (numbered from [firstAnnotationObject]), an /Info dictionary, and
     * [padding] bytes of a comment (to make documents big enough for memory oracles).
     */
    fun write(
        pages: List<Page>,
        info: String = "<< /Producer (Nucleus torture) >>",
        annotations: List<String> = emptyList(),
        padding: Int = 0,
        catalogExtra: String = "",
    ): ByteArray {
        // 1 catalog, 2 pages, 3 font, 4 info, then per page (page, content), then annotations.
        val objects = ArrayList<String>()
        objects += "<< /Type /Catalog /Pages 2 0 R $catalogExtra>>"
        val kids = pages.indices.joinToString(" ") { "${5 + it * 2} 0 R" }
        objects += "<< /Type /Pages /Kids [$kids] /Count ${pages.size} >>"
        objects += "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"
        objects += info
        pages.forEachIndexed { index, page ->
            objects +=
                "<< /Type /Page /Parent 2 0 R /MediaBox ${page.mediaBox} " +
                "/Contents ${6 + index * 2} 0 R /Resources ${page.resources} ${page.extra}>>"
            objects += "<< /Length ${page.content.length} >>\nstream\n${page.content}endstream"
        }
        objects += annotations
        val out = StringBuilder("%PDF-1.7\n")
        if (padding > 0) {
            // Comment lines are ignored by the parser but count in the offsets.
            val line = "%" + "x".repeat(254) + "\n"
            repeat(padding / line.length + 1) { out.append(line) }
        }
        val offsets = ArrayList<Int>()
        objects.forEachIndexed { index, body ->
            offsets += out.length
            out.append("${index + 1} 0 obj\n$body\nendobj\n")
        }
        val xref = out.length
        out.append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { out.append(it.toString().padStart(10, '0')).append(" 00000 n \n") }
        out.append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R /Info 4 0 R >>\nstartxref\n$xref\n%%EOF\n")
        // ASCII only: one byte per char, so the offsets hold.
        return out.toString().encodeToByteArray()
    }

    /** A UTF-16BE hex string with a BOM, for text strings outside ASCII. */
    fun utf16Hex(text: String): String =
        "<FEFF" +
            text
                .map {
                    it.code
                        .toString(16)
                        .uppercase()
                        .padStart(4, '0')
                }.joinToString("") + ">"
}

/** The two-page document of [PdfiumDocumentTest]: text, an URI link, a GoTo link, a red square. */
internal object TestPdf {
    val bytes: ByteArray by lazy {
        val page1 =
            "BT /F1 24 Tf 72 700 Td (Hello PDFium) Tj ET\n" +
                "BT /F1 12 Tf 72 650 Td (Docs at https://example.com/docs today) Tj ET\n" +
                "BT /F1 12 Tf 72 505 Td (Nucleus site) Tj ET\n" +
                "BT /F1 12 Tf 72 455 Td (Go to page two) Tj ET\n"
        // Objects: 5/6 page 1, 7/8 page 2, 9 and 10 the annotations.
        PdfWriter.write(
            pages =
                listOf(
                    PdfWriter.Page(612, 792, page1, "/Annots [9 0 R 10 0 R] "),
                    PdfWriter.Page(300, 400, "1 0 0 rg 50 50 200 200 re f\n"),
                ),
            info = "<< /Title ${PdfWriter.utf16Hex("Nucleus 📄 Test")} /Author (Nucleus) >>",
            annotations =
                listOf(
                    "<< /Type /Annot /Subtype /Link /Rect [72 500 200 520] /Border [0 0 0] " +
                        "/A << /S /URI /URI (https://nucleusframework.dev) >> >>",
                    "<< /Type /Annot /Subtype /Link /Rect [72 450 200 470] /Border [0 0 0] /Dest [7 0 R /Fit] >>",
                ),
        )
    }
}

/**
 * Document [id] with [pageCount] pages: page p is filled with [color] (id, p), says
 * "doc <id> page <p>", links to the next page (GoTo) and to `https://nucleus.test/<id>/<p>`.
 */
internal class ColoredPdf(
    val id: Int,
    val pageCount: Int,
    padding: Int = 0,
) {
    val bytes: ByteArray =
        PdfWriter.write(
            pages =
                (0 until pageCount).map { p ->
                    val (r, g, b) = color(id, p)
                    val fill = "${r / 255.0} ${g / 255.0} ${b / 255.0} rg 0 0 ${width(p)} ${height(p)} re f\n"
                    // At the top: the centre of every rendering stays pure fill, the pixel oracle.
                    val text = "0 0 0 rg BT /F1 8 Tf 2 ${height(p) - 10} Td (${text(id, p)}) Tj ET\n"
                    val annots = "/Annots [${annotationObject(p)} 0 R] "
                    PdfWriter.Page(width(p), height(p), fill + text, annots)
                },
            info = "<< /Title (Colored $id) >>",
            annotations =
                (0 until pageCount).map { p ->
                    val target = 5 + ((p + 1) % pageCount) * 2
                    if (p % 2 == 0) {
                        "<< /Type /Annot /Subtype /Link /Rect [0 0 20 20] /Border [0 0 0] /Dest [$target 0 R /Fit] >>"
                    } else {
                        "<< /Type /Annot /Subtype /Link /Rect [0 0 20 20] /Border [0 0 0] /A << /S /URI /URI (${uri(
                            id,
                            p,
                        )}) >> >>"
                    }
                },
            padding = padding,
        )

    private fun annotationObject(page: Int): Int = 5 + pageCount * 2 + page

    companion object {
        /** Distinct, fully saturated channels so rounding never makes two pages collide. */
        fun color(
            id: Int,
            page: Int,
        ): Triple<Int, Int, Int> = Triple((id * 40) % 256, (page * 40) % 256, if ((id + page) % 2 == 0) 255 else 0)

        fun width(page: Int): Int = 100 + page * 10

        fun height(page: Int): Int = 140 + page * 5

        fun text(
            id: Int,
            page: Int,
        ): String = "doc $id page $page"

        fun uri(
            id: Int,
            page: Int,
        ): String = "https://nucleus.test/$id/$page"
    }
}

/** One page saying "ABA" in a Type1 font whose ToUnicode maps 'B' outside the BMP (U+1F4C4). */
internal object NonBmpPdf {
    val bytes: ByteArray by lazy {
        val cmap =
            "/CIDInit /ProcSet findresource begin 12 dict begin begincmap\n" +
                "/CMapName /Nucleus def 1 begincodespacerange <00> <FF> endcodespacerange\n" +
                "2 beginbfchar <41> <0041> <42> <D83DDCC4> endbfchar\n" +
                "endcmap CMapName currentdict /CMap defineresource pop end end\n"
        // Objects: 5/6 the page, 7 the font, 8 its ToUnicode stream.
        PdfWriter.write(
            pages =
                listOf(
                    PdfWriter.Page(
                        200,
                        100,
                        "BT /F2 24 Tf 10 40 Td (ABA) Tj ET\n",
                        resources = "<< /Font << /F2 7 0 R >> >>",
                    ),
                ),
            annotations =
                listOf(
                    "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /ToUnicode 8 0 R >>",
                    "<< /Length ${cmap.length} >>\nstream\n${cmap}endstream",
                ),
        )
    }
}

/**
 * The document of [PdfFeaturesTest]: an outline, page labels, an AcroForm (text field, check
 * box, combo box), an embedded file and searchable text on both pages.
 */
internal object FeaturesPdf {
    private fun stream(
        dict: String,
        content: String,
    ) = "<< $dict /Length ${content.length} >>\nstream\n${content}endstream"

    val bytes: ByteArray by lazy {
        // Objects: 5/6 page 1, 7/8 page 2, then 9.. below.
        PdfWriter.write(
            pages =
                listOf(
                    PdfWriter.Page(
                        612,
                        792,
                        "BT /F1 18 Tf 72 700 Td (Hello target, and target again) Tj ET\n",
                        "/Annots [9 0 R 10 0 R 11 0 R] ",
                    ),
                    PdfWriter.Page(300, 400, "BT /F1 12 Tf 20 300 Td (Second target page) Tj ET\n"),
                ),
            info = "<< /Title (Features) >>",
            catalogExtra =
                "/AcroForm 12 0 R /Outlines 13 0 R /Names << /EmbeddedFiles 20 0 R >> " +
                    "/PageLabels << /Nums [0 << /S /r >> 1 << /P (A-) /S /D /St 3 >>] >> ",
            annotations =
                listOf(
                    // 9: text field
                    "<< /Type /Annot /Subtype /Widget /FT /Tx /T (name) /V (Ada) /Rect [72 600 272 620] " +
                        "/P 5 0 R /DA (/Helv 12 Tf 0 g) /F 4 >>",
                    // 10: check box
                    "<< /Type /Annot /Subtype /Widget /FT /Btn /T (agree) /V /Off /AS /Off /Rect [72 560 92 580] " +
                        "/P 5 0 R /DA (/ZaDb 12 Tf 0 g) /MK << /CA (4) >> /F 4 " +
                        "/AP << /N << /Yes 17 0 R /Off 18 0 R >> >> >>",
                    // 11: combo box
                    "<< /Type /Annot /Subtype /Widget /FT /Ch /Ff 131072 /T (color) /Opt [(Red) (Green) (Blue)] " +
                        "/V (Green) /Rect [72 520 272 540] /P 5 0 R /DA (/Helv 12 Tf 0 g) /F 4 >>",
                    // 12: the form
                    "<< /Fields [9 0 R 10 0 R 11 0 R] /DA (/Helv 0 Tf 0 g) " +
                        "/DR << /Font << /Helv 3 0 R /ZaDb 19 0 R >> >> >>",
                    // 13..16: the outline
                    "<< /Type /Outlines /First 14 0 R /Last 15 0 R /Count 3 >>",
                    "<< /Title (Chapter 1) /Parent 13 0 R /Next 15 0 R /First 16 0 R /Last 16 0 R /Count 1 " +
                        "/Dest [5 0 R /Fit] >>",
                    "<< /Title (Chapter 2) /Parent 13 0 R /Prev 14 0 R /Dest [7 0 R /Fit] >>",
                    "<< /Title (Section 1.1) /Parent 14 0 R /A << /S /URI /URI (https://example.com/s11) >> >>",
                    // 17, 18: the check box's appearances; 19: its font
                    stream("/Type /XObject /Subtype /Form /BBox [0 0 20 20]", "0 0 0 rg 4 4 12 12 re f\n"),
                    stream("/Type /XObject /Subtype /Form /BBox [0 0 20 20]", ""),
                    "<< /Type /Font /Subtype /Type1 /BaseFont /ZapfDingbats >>",
                    // 20..22: the embedded file
                    "<< /Names [(notes.txt) 21 0 R] >>",
                    "<< /Type /Filespec /F (notes.txt) /UF (notes.txt) /EF << /F 22 0 R >> >>",
                    stream("/Type /EmbeddedFile", "hello world"),
                ),
        )
    }
}
