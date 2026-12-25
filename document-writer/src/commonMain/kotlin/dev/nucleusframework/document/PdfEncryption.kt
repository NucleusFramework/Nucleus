// Permission bits (ISO 32000-1, table 22).
@file:Suppress("MagicNumber")

package dev.nucleusframework.document

/** What readers let someone do who opened the document with the user password. */
public enum class PdfPermission(
    /** From 1. */
    internal val bit: Int,
) {
    /** Print, perhaps at a low quality. */
    PRINT(3),

    /** Print at full quality; needs [PRINT]. */
    PRINT_HIGH_QUALITY(12),

    /** Change the contents. */
    MODIFY(4),

    /** Copy texts and images. */
    COPY(5),

    /** Add and change annotations. */
    ANNOTATE(6),

    /** Fill in fields. */
    FILL_FORMS(9),

    /** Insert, turn and remove pages. */
    ASSEMBLE(11),
}

/**
 * Encrypts a document with AES-256 (the scheme of PDF 2.0, which current readers open).
 *
 * [userPassword] opens it; when empty, anyone can, within [permissions]. [ownerPassword] opens it
 * with every right. Permissions are a request that honest readers follow, not a protection:
 * only the user password keeps the contents secret, and only if it is hard to guess.
 *
 * Passwords count for their first 127 UTF-8 bytes. Give them composed (NFKC) when they are not
 * plain ASCII: readers compose what is typed.
 */
public class PdfEncryption(
    internal val userPassword: String,
    internal val ownerPassword: String,
    permissions: Set<PdfPermission> = PdfPermission.entries.toSet(),
) {
    /** What the user password allows. */
    public val permissions: Set<PdfPermission> = permissions.toSet()

    init {
        require(ownerPassword.isNotEmpty()) { "The owner password cannot be empty: anyone would have every right" }
        require(ownerPassword != userPassword || this.permissions.size == PdfPermission.entries.size) {
            "With one password for both, the user has every right: permissions would mean nothing"
        }
    }

    override fun toString(): String = "PdfEncryption(permissions=$permissions)"
}
