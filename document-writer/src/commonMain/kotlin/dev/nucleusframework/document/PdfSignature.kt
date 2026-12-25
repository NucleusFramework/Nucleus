package dev.nucleusframework.document

/**
 * Makes the signature of a file, with keys and certificates that are its business: a key store, a
 * card, a service. Receives the bytes to sign with [update], in order, then [sign].
 */
public interface PdfSigner {
    /** The next [length] bytes to sign, from [offset] of [bytes]; copy what outlives the call. */
    public fun update(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    )

    /**
     * The signature of all the bytes received: a detached CMS (PKCS 7) `SignedData`, DER-encoded,
     * with the signer's certificate.
     */
    public fun sign(): ByteArray
}

/** Signs a document as a whole, invisibly: any later change shows. One signature, for a new file. */
public class PdfSignature(
    internal val signer: PdfSigner,
    /** Who signs, for those who read it; the certificate is what counts. */
    internal val name: String? = null,
    /** Why. */
    internal val reason: String? = null,
    /** Where. */
    internal val location: String? = null,
    /** When, as the signer says it. */
    internal val date: PdfDate? = null,
    /** The room kept for [PdfSigner.sign]'s answer: more for long certificate chains and timestamps. */
    internal val maxSize: Int = 16_384,
) {
    init {
        require(maxSize in MIN_SIZE..MAX_SIZE) { "maxSize must be between $MIN_SIZE and $MAX_SIZE bytes, was $maxSize" }
    }

    private companion object {
        const val MIN_SIZE = 256
        const val MAX_SIZE = 1 shl 20
    }
}
