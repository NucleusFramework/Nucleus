package dev.nucleusframework.pdf

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The document API beyond rendering, on [FeaturesPdf], on every platform's PDFium. */
class PdfFeaturesTest {
    private suspend fun <T> withDoc(
        bytes: ByteArray = FeaturesPdf.bytes,
        block: suspend (PdfDocument) -> T,
    ): T {
        val doc = openPdfDocument(bytes)
        try {
            return block(doc)
        } finally {
            doc.close()
        }
    }

    @Test
    fun readsDocumentInfoOutlineLabelsAndAttachments() =
        runTest {
            withDoc { doc ->
                val info = assertNotNull(doc.info())
                assertEquals(17, info.fileVersion)
                assertEquals(1, info.attachmentCount)
                assertEquals(0, info.signatureCount)
                assertTrue(info.allows(PdfPermission.PRINT))

                val outline = doc.outline()
                assertEquals(listOf("Chapter 1", "Chapter 2"), outline.map { it.title })
                assertEquals(listOf(0, 1), outline.map { it.pageIndex })
                val section = outline[0].children.single()
                assertEquals("Section 1.1", section.title)
                assertEquals("https://example.com/s11", section.uri)

                assertEquals("i", doc.pageLabel(0))
                assertEquals("A-3", doc.pageLabel(1))

                val attachment = doc.attachments().single()
                assertEquals("notes.txt", attachment.name)
                assertContentEquals("hello world".encodeToByteArray(), doc.attachmentBytes(attachment.index))
                assertTrue(doc.signatures().isEmpty())
            }
        }

    @Test
    fun searchesAcrossPages() =
        runTest {
            withDoc { doc ->
                val matches = doc.search("target")
                assertEquals(listOf(0, 0, 1), matches.map { it.pageIndex })
                assertTrue(matches.all { it.charCount == 6 && it.rects.isNotEmpty() })
                assertTrue(matches[0].rects[0].left in 60f..200f)
                assertTrue(doc.search("TARGET", matchCase = true).isEmpty())
                assertEquals(3, doc.search("TARGET").size)
                assertEquals(1, doc.search("target", pages = 1..1).size)
                assertEquals(1, doc.search("target", limit = 1).size)
            }
        }

    @Test
    fun readsAndFillsFormFields() =
        runTest {
            val saved =
                withDoc { doc ->
                    val widgets = doc.annotations(0)
                    assertEquals(3, widgets.size)
                    assertTrue(widgets.all { it.type == PdfAnnotationType.WIDGET })
                    val (text, check, combo) = widgets.map { assertNotNull(it.formField) }
                    assertEquals(PdfFormFieldType.TEXT_FIELD, text.type)
                    assertEquals("name", text.name)
                    assertEquals("Ada", text.value)
                    assertEquals(PdfFormFieldType.CHECKBOX, check.type)
                    assertEquals(false, check.isChecked)
                    assertEquals(PdfFormFieldType.COMBO_BOX, combo.type)
                    assertEquals(listOf("Red", "Green", "Blue"), combo.options.map { it.label })
                    assertEquals(listOf(false, true, false), combo.options.map { it.isSelected })

                    assertTrue(doc.setFormFieldText(0, 0, "Grace Hopper"))
                    assertTrue(doc.setFormFieldChecked(0, 1, true))
                    assertTrue(doc.selectFormFieldOption(0, 2, 2))
                    val after = doc.annotations(0).map { assertNotNull(it.formField) }
                    assertEquals("Grace Hopper", after[0].value)
                    assertEquals(true, after[1].isChecked)
                    assertEquals("Blue", after[2].value)
                    assertNotNull(doc.save())
                }
            withDoc(saved) { doc ->
                val fields = doc.annotations(0).map { assertNotNull(it.formField) }
                assertEquals("Grace Hopper", fields[0].value)
                assertEquals(true, fields[1].isChecked)
                assertEquals("Blue", fields[2].value)
            }
        }

    @Test
    fun typesIntoAFieldThroughFormEvents() =
        runTest {
            withDoc { doc ->
                // The text field spans [72 600 272 620].
                doc.formEvent(0, PdfFormEvent.MouseDown(170f, 610f))
                val up = doc.formEvent(0, PdfFormEvent.MouseUp(170f, 610f))
                assertEquals(0, up.focusedAnnotationIndex)
                doc.formEvent(0, PdfFormEvent.SelectAll())
                for (c in "Lovelace") doc.formEvent(0, PdfFormEvent.Char(c.code))
                val typed = doc.formEvent(0, PdfFormEvent.KeyUp(0))
                assertEquals("Lovelace", typed.focusedText)
                val killed = doc.formEvent(0, PdfFormEvent.KillFocus())
                assertEquals(-1, killed.focusedAnnotationIndex)
                assertEquals("Lovelace", doc.annotations(0)[0].formField?.value)
            }
        }

    /** Presses with no pointer move before them (touch): each lands on the widget under it. */
    @Test
    fun pressesMoveTheFocusFromWidgetToWidget() =
        runTest {
            withDoc { doc ->
                val down = doc.formEvent(0, PdfFormEvent.MouseDown(82f, 570f))
                assertTrue(down.handled)
                doc.formEvent(0, PdfFormEvent.MouseUp(82f, 570f))
                assertEquals(true, doc.annotations(0)[1].formField?.isChecked)
                doc.formEvent(0, PdfFormEvent.MouseDown(170f, 610f))
                val up = doc.formEvent(0, PdfFormEvent.MouseUp(170f, 610f))
                assertEquals(0, up.focusedAnnotationIndex)
                // The release went to the text field, not to the check box that had the focus.
                assertEquals(true, doc.annotations(0)[1].formField?.isChecked)
            }
        }

    @Test
    fun addsUpdatesAndRemovesAnnotations() =
        runTest {
            val saved =
                withDoc { doc ->
                    val match = doc.search("Hello").single()
                    val index = doc.markText(match, contents = "note")
                    assertEquals(3, index)
                    val ink =
                        doc.addAnnotation(
                            1,
                            PdfAnnotationSpec(
                                PdfAnnotationType.INK,
                                PdfRect(10f, 10f, 100f, 100f),
                                color = PdfColor(0, 0, 255),
                                inkStrokes = listOf(listOf(PdfPoint(10f, 10f), PdfPoint(100f, 100f))),
                                borderWidth = 3f,
                            ),
                        )
                    assertEquals(0, ink)
                    val highlight = doc.annotations(0)[index]
                    assertEquals(PdfAnnotationType.HIGHLIGHT, highlight.type)
                    assertEquals("note", highlight.contents)
                    assertEquals(1, highlight.quadPoints.size)
                    assertEquals(PdfColor(255, 235, 59), highlight.color)

                    assertTrue(doc.updateAnnotation(0, index, PdfAnnotationUpdate(contents = "edited", author = "me")))
                    assertEquals("edited", doc.annotations(0)[index].contents)
                    assertEquals("me", doc.annotations(0)[index].author)
                    assertNotNull(doc.save())
                }
            withDoc(saved) { doc ->
                assertEquals(4, doc.annotations(0).size)
                assertEquals("edited", doc.annotations(0)[3].contents)
                assertEquals(PdfAnnotationType.INK, doc.annotations(1).single().type)
                assertTrue(doc.removeAnnotation(0, 3))
                assertEquals(3, doc.annotations(0).size)
            }
        }

    @Test
    fun editsPagesAndSavesThem() =
        runTest {
            val saved =
                withDoc { doc ->
                    assertTrue(doc.insertBlankPage(at = 1, width = 200f, height = 100f))
                    assertEquals(3, doc.pageCount)
                    assertEquals(PageSize(200f, 100f), doc.pageSize(1))
                    assertTrue(doc.addText(1, "Added text", 10f, 50f, fontSize = 14f))
                    assertTrue("Added text" in doc.pageText(1), doc.pageText(1))

                    assertTrue(doc.rotatePage(1, 1))
                    assertEquals(1, doc.pageRotation(1))
                    assertEquals(PageSize(100f, 200f), doc.pageSize(1))

                    val other = openPdfDocument(TestPdf.bytes)
                    try {
                        assertTrue(doc.importPages(other, listOf(1)))
                    } finally {
                        other.close()
                    }
                    assertEquals(4, doc.pageCount)
                    assertEquals(PageSize(300f, 400f), doc.pageSize(3))

                    assertTrue(doc.movePages(listOf(3), 0))
                    assertEquals(PageSize(300f, 400f), doc.pageSize(0))
                    assertTrue(doc.deletePage(0))
                    assertEquals(3, doc.pageCount)
                    assertTrue("Hello target" in doc.pageText(0))
                    assertNotNull(doc.save(PdfSaveOptions(version = 16)))
                }
            withDoc(saved) { doc ->
                assertEquals(3, doc.pageCount)
                assertEquals(16, doc.info()?.fileVersion)
                assertTrue("Added text" in doc.pageText(1))
                assertEquals(1, doc.pageRotation(1))
            }
        }

    @Test
    fun flattensFormFieldsIntoTheContent() =
        runTest {
            withDoc { doc ->
                assertTrue(doc.setFormFieldText(0, 0, "Flat"))
                assertTrue(doc.flattenPage(0))
                assertTrue(doc.annotations(0).none { it.type == PdfAnnotationType.WIDGET })
                assertTrue("Flat" in doc.pageText(0), doc.pageText(0))
            }
        }

    @Test
    fun createsADocumentWithAnImage() =
        runTest {
            val doc = createPdfDocument()
            val bytes =
                try {
                    assertEquals(0, doc.pageCount)
                    assertTrue(doc.insertBlankPage(width = 100f, height = 100f))
                    val red = ByteArray(4 * 4 * 4) { i -> if (i % 4 == 0 || i % 4 == 3) -1 else 0 }
                    assertTrue(doc.addImage(0, PdfRect(0f, 0f, 100f, 100f), PdfBitmap(4, 4, red)))
                    assertTrue(doc.addText(0, "Made here", 5f, 5f))
                    assertNotNull(doc.save())
                } finally {
                    doc.close()
                }
            withDoc(bytes) { reopened ->
                assertEquals(1, reopened.pageCount)
                assertTrue("Made here" in reopened.pageText(0))
                val bitmap = assertNotNull(reopened.renderPage(0, 50, 50))
                assertEquals(0xFFFF0000.toInt(), bitmap.argb(25, 20))
            }
        }

    @Test
    fun answersLikeAnEmptyDocumentOnceClosed() =
        runTest {
            val doc = openPdfDocument(FeaturesPdf.bytes)
            doc.close()
            assertEquals(null, doc.info())
            assertTrue(doc.outline().isEmpty())
            assertTrue(doc.search("target").isEmpty())
            assertEquals(false, doc.deletePage(0))
            assertEquals(null, doc.save())
        }
}
