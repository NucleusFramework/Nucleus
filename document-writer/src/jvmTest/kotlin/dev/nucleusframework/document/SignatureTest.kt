package dev.nucleusframework.document

import dev.nucleusframework.pdf.openPdfDocument
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.X509Certificate
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SignatureTest {
    @Test
    fun aSignedFileHoldsItsSignature() {
        for (encryption in listOf(null, PdfEncryption("", "own"))) {
            val signer = TestSigner()
            val pdf = signed(signer, encryption)
            File("build/samples")
                .apply { mkdirs() }
                .resolve(
                    if (encryption ==
                        null
                    ) {
                        "signed.pdf"
                    } else {
                        "signed-encrypted.pdf"
                    },
                ).writeBytes(pdf)
            val text = pdf.toString(Charsets.ISO_8859_1)
            val (a, b, c, d) = assertNotNull(Regex("/ByteRange\\[(\\d+) (\\d+) (\\d+) (\\d+)]").find(text)).destructured
            assertEquals("0", a)
            assertEquals(pdf.size, c.toInt() + d.toInt())
            assertTrue(text[b.toInt()] == '<' && text[c.toInt() - 1] == '>')
            // What the signer was given is what the range says
            val covered = pdf.copyOf(b.toInt()) + pdf.copyOfRange(c.toInt(), pdf.size)
            assertContentEquals(MessageDigest.getInstance("SHA-256").digest(covered), signer.digest)
            runBlocking {
                openPdfDocument(pdf).use { document ->
                    val signature = document.signatures().single()
                    assertEquals("סיבה", signature.reason)
                    assertEquals("D:20261224150000+02'00'", signature.signingTime)
                    assertEquals("HELLO", document.pageText(0).trim())
                }
            }
        }
    }

    @Test
    fun aSignatureTooLongOrFailingEndsTheDocument() {
        val long = PdfWriterOptions(signature = PdfSignature(TestSigner(), maxSize = 256))
        assertTrue(
            "maxSize" in
                assertFailsWith<IllegalStateException> { buildPdf(long) { page(PageSize.A4) {} } }.message.orEmpty(),
        )
        val failing =
            object : PdfSigner {
                override fun update(
                    bytes: ByteArray,
                    offset: Int,
                    length: Int,
                ) = Unit

                override fun sign(): ByteArray = throw UnsupportedOperationException("no card")
            }
        val writer = PdfWriter({ _, _, _ -> }, PdfWriterOptions(signature = PdfSignature(failing)))
        writer.page(PageSize.A4) {}
        assertFailsWith<UnsupportedOperationException> { writer.finish() }
        assertFailsWith<IllegalStateException> { writer.finish() }
    }

    private fun signed(
        signer: PdfSigner,
        encryption: PdfEncryption?,
    ): ByteArray {
        val signature = PdfSignature(signer, "Nucleus", "סיבה", "Test", PdfDate(2026, 12, 24, 15, offsetMinutes = 120))
        return buildPdf(PdfWriterOptions(encryption = encryption, signature = signature)) {
            val font = font(TestFonts.trueType)
            repeat(3) { page(PageSize.A5) { text(font, 20f, 50f, 300f, "HELLO") } }
        }
    }
}

/** A detached CMS signature, RSA over SHA-256, by a certificate made on the spot. */
private class TestSigner : PdfSigner {
    private val hash = MessageDigest.getInstance("SHA-256")
    lateinit var digest: ByteArray

    override fun update(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) = hash.update(bytes, offset, length)

    override fun sign(): ByteArray {
        digest = hash.digest()
        val sha256 = der(SEQUENCE, oid(0x60, 0x86, 0x48, 0x01, 0x65, 0x03, 0x04, 0x02, 0x01), der(5))
        val data = oid(*PKCS7, 0x01)
        val attributes =
            der(SEQUENCE, oid(*PKCS9, 0x03), der(SET, data)) +
                der(SEQUENCE, oid(*PKCS9, 0x04), der(SET, der(4, digest)))
        val value =
            Signature.getInstance("SHA256withRSA").run {
                initSign(key)
                update(der(SET, attributes))
                sign()
            }
        val issuer =
            der(SEQUENCE, certificate.issuerX500Principal.encoded, der(2, certificate.serialNumber.toByteArray()))
        val rsa = der(SEQUENCE, oid(0x2A, 0x86, 0x48, 0x86, 0xF7, 0x0D, 0x01, 0x01, 0x01), der(5))
        val info = der(SEQUENCE, der(2, byteArrayOf(1)), issuer, sha256, der(0xA0, attributes), rsa, der(4, value))
        val content =
            der(
                SEQUENCE,
                der(2, byteArrayOf(1)),
                der(SET, sha256),
                der(SEQUENCE, data),
                der(0xA0, certificate.encoded),
                der(SET, info),
            )
        return der(SEQUENCE, oid(*PKCS7, 0x02), der(0xA0, content))
    }

    private companion object {
        const val SEQUENCE = 0x30
        const val SET = 0x31
        val PKCS7 = intArrayOf(0x2A, 0x86, 0x48, 0x86, 0xF7, 0x0D, 0x01, 0x07)
        val PKCS9 = intArrayOf(0x2A, 0x86, 0x48, 0x86, 0xF7, 0x0D, 0x01, 0x09)

        val store: KeyStore by lazy {
            val file = File.createTempFile("signer", ".p12").apply { delete() }
            val tool = File(System.getProperty("java.home"), "bin/keytool").path
            val command =
                listOf(
                    tool,
                    "-genkeypair",
                    "-alias",
                    "a",
                    "-keyalg",
                    "RSA",
                    "-keysize",
                    "2048",
                    "-dname",
                    "CN=Nucleus Test",
                ) +
                    listOf(
                        "-storetype",
                        "PKCS12",
                        "-storepass",
                        "password",
                        "-keystore",
                        file.path,
                        "-ext",
                        "KU=digitalSignature,nonRepudiation",
                    )
            check(ProcessBuilder(command).redirectErrorStream(true).start().waitFor() == 0) { "keytool failed" }
            KeyStore
                .getInstance("PKCS12")
                .apply {
                    file.inputStream().use { load(it, "password".toCharArray()) }
                }.also { file.delete() }
        }
        val key by lazy { store.getKey("a", "password".toCharArray()) as PrivateKey }
        val certificate by lazy { store.getCertificate("a") as X509Certificate }

        fun oid(vararg bytes: Int) = der(6, ByteArray(bytes.size) { bytes[it].toByte() })

        fun der(
            tag: Int,
            vararg parts: ByteArray,
        ): ByteArray {
            val out = ByteArrayOutputStream()
            val size = parts.sumOf { it.size }
            out.write(tag)
            when {
                size < 0x80 -> out.write(size)
                size < 0x100 -> out.write(byteArrayOf(0x81.toByte(), size.toByte()))
                else -> out.write(byteArrayOf(0x82.toByte(), (size shr 8).toByte(), size.toByte()))
            }
            parts.forEach(out::write)
            return out.toByteArray()
        }
    }
}
