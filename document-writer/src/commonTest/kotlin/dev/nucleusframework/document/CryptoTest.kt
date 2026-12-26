package dev.nucleusframework.document

import dev.nucleusframework.document.internal.crypto.Aes
import dev.nucleusframework.document.internal.crypto.Sha2
import dev.nucleusframework.document.internal.crypto.secureRandomBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The examples of the standards, on every platform. */
class CryptoTest {
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun hashesOfTheStandard() {
        val abc = "abc".encodeToByteArray()
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hex(Sha2.sha256(abc)))
        assertEquals(
            "cb00753f45a35e8bb5a03d699ac65007272c32ab0eded1631a8b605a43ff5bed8086072ba1e7cc2358baeca134c825a7",
            hex(Sha2.sha384(abc)),
        )
        assertTrue(hex(Sha2.sha512(abc)).startsWith("ddaf35a193617abacc417349ae204131"))
    }

    @Test
    fun ciphersOfTheStandard() {
        val block = bytes("00112233445566778899aabbccddeeff")
        val none = ByteArray(16)
        assertEquals("69c4e0d86a7b0430d8cdb78070b4c55a", hex(Aes(ByteArray(16) { it.toByte() }).cbc(block, none)))
        assertEquals("8ea2b7ca516745bfeafc49904b496089", hex(Aes(ByteArray(32) { it.toByte() }).cbc(block, none)))
    }

    @Test
    fun randomBytesAreNotTheSameTwice() {
        assertEquals(40, secureRandomBytes(40).size)
        assertTrue(hex(secureRandomBytes(16)) != hex(secureRandomBytes(16)))
        assertTrue(secureRandomBytes(200).toSet().size > 50)
    }

    @Test
    fun encryptedFilesShowNothing() {
        val options = PdfWriterOptions(encryption = PdfEncryption("open", "own"))
        val make = {
            buildPdf(options) {
                metadata = PdfDocumentMetadata(title = "TOP SECRET", language = "he-IL")
                page(PageSize.A4) { text(font(this), 12f, 10f, 10f, "HELLO") }
            }
        }
        val pdf = make()
        val text = CharArray(pdf.size) { (pdf[it].toInt() and 0xFF).toChar() }.concatToString()
        assertTrue("/Encrypt " in text && "SECRET" !in text && "NucleusTest" !in text)
        // Apple's readers want the catalog in the clear, without what it says
        assertTrue("0 obj\n<</Type/Catalog" in text && "he-IL" !in text)
        // Another key each time
        assertTrue(!pdf.contentEquals(make()))
    }

    private fun font(canvas: PdfCanvas) = canvas.writer.font(TestFonts.trueType)

    @Test
    fun meaninglessProtectionsAreRefused() {
        assertFailsWith<IllegalArgumentException> { PdfEncryption("a", "") }
        assertFailsWith<IllegalArgumentException> { PdfEncryption("a", "a", emptySet()) }
        assertFailsWith<IllegalArgumentException> {
            PdfWriterOptions(PdfConformance.PDF_A_2B, encryption = PdfEncryption("", "own"))
        }
        assertTrue("own" !in PdfEncryption("", "own").toString().substringBefore("permissions"))
    }
}
