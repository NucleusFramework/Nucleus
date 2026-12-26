package dev.nucleusframework.document

import dev.nucleusframework.document.internal.crypto.Aes
import dev.nucleusframework.document.internal.crypto.Sha2
import dev.nucleusframework.pdf.PdfPasswordException
import dev.nucleusframework.pdf.openPdfDocument
import kotlinx.coroutines.runBlocking
import java.io.File
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import dev.nucleusframework.pdf.PdfPermission as Read

/** The JDK's ciphers against ours, and PDFium against the files they protect. */
class CryptoOracleTest {
    @Test
    fun theJdkAgrees() =
        Fuzz.run("crypto to the JDK", 2000) { random ->
            val data = random.nextBytes(random.nextInt(600))
            assertContentEquals(MessageDigest.getInstance("SHA-256").digest(data), Sha2.sha256(data))
            assertContentEquals(MessageDigest.getInstance("SHA-384").digest(data), Sha2.sha384(data))
            assertContentEquals(MessageDigest.getInstance("SHA-512").digest(data), Sha2.sha512(data))
            val key = random.nextBytes(if (random.nextBoolean()) 16 else 32)
            val iv = random.nextBytes(16)
            val jdk = Cipher.getInstance("AES/CBC/PKCS5Padding")
            jdk.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            assertContentEquals(iv + jdk.doFinal(data), Aes(key).seal(data, data.size, iv))
        }

    @Test
    fun passwordsOpenAndNothingElseDoes() =
        Fuzz.run("encrypted files", 60) { random ->
            fun word() =
                CharArray(1 + random.nextInt(30)) {
                    listOf('a' + random.nextInt(26), 'א' + random.nextInt(27)).random(random)
                }.concatToString()
            val user = if (random.nextInt(4) == 0) "" else word()
            val owner = word() + "!"
            val allowed = PdfPermission.entries.filter { random.nextBoolean() }.toSet()
            val pdf =
                buildPdf(PdfWriterOptions(encryption = PdfEncryption(user, owner, allowed))) {
                    metadata = PdfDocumentMetadata(title = "סוד")
                    val font = font(TestFonts.postScript)
                    page(PageSize.A5) {
                        text(font, 12f, 50f, 50f, "HELLO")
                        link(PageRectangle(0f, 0f, 9f, 9f), PdfTarget.uri("https://example.org"))
                    }
                    outline { entry("אחד", PdfTarget.page(0)) }
                    attach("a.txt", "data".encodeToByteArray(), "text/plain", modified = PdfDate(2026, 1, 1))
                }
            File("build/samples").apply { mkdirs() }.resolve("encrypted.pdf").writeBytes(pdf)
            runBlocking {
                assertFailsWith<PdfPasswordException> { openPdfDocument(pdf, "wrong") }
                if (user.isNotEmpty()) assertFailsWith<PdfPasswordException> { openPdfDocument(pdf) }
                for (password in listOf(user, owner)) {
                    openPdfDocument(pdf, password).use { document ->
                        assertEquals("HELLO", document.pageText(0).trim())
                        assertEquals("סוד", document.metadata.title)
                        assertEquals("אחד", document.outline().single().title)
                        assertEquals(
                            "https://example.org",
                            document
                                .pageLinks(0)
                                .links
                                .single()
                                .uri,
                        )
                        assertEquals("data", document.attachmentBytes(0)?.decodeToString())
                        val info = assertNotNull(document.info())
                        assertEquals(6, info.securityHandlerRevision)
                        if (password == user) {
                            assertEquals(PdfPermission.COPY in allowed, info.allows(Read.COPY))
                            assertEquals(PdfPermission.PRINT in allowed, info.allows(Read.PRINT))
                            assertEquals(PdfPermission.ASSEMBLE in allowed, info.allows(Read.ASSEMBLE))
                            assertEquals(PdfPermission.FILL_FORMS in allowed, info.allows(Read.FILL_FORMS))
                        }
                    }
                }
            }
        }
}
