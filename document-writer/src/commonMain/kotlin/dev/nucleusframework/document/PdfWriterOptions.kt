@file:Suppress("MagicNumber") // The parts of PDF/A, the calendar

package dev.nucleusframework.document

/** The archiving and accessibility standards a [PdfWriter] can be held to. */
public enum class PdfConformance(
    internal val part: Int,
    internal val level: String,
) {
    /** PDF/A-2b: looks the same for ever. */
    PDF_A_2B(2, "B"),

    /** PDF/A-2u: [PDF_A_2B], and its text can be searched and copied. */
    PDF_A_2U(2, "U"),

    /** PDF/A-3b: [PDF_A_2B], with attached files of any kind. */
    PDF_A_3B(3, "B"),

    /** PDF/A-3u: [PDF_A_2U], with attached files of any kind. */
    PDF_A_3U(3, "U"),
}

/** How a document is written, for its whole length. */
public class PdfWriterOptions(
    /** A PDF/A standard to follow; what it forbids throws [PdfConformanceException]. */
    public val conformance: PdfConformance? = null,
    /**
     * Whether the document tells its structure to screen readers: [PdfCanvas.content] and
     * [PdfWriter.structure] then describe it.
     */
    public val tagged: Boolean = false,
    /**
     * Declares PDF/UA-1, the accessibility standard: needs [tagged], a title and a language, and
     * all that carries meaning in the structure. What a program can check is checked.
     */
    public val universalAccessibility: Boolean = false,
    /** Encrypts the document; not with [conformance], which forbids it. */
    public val encryption: PdfEncryption? = null,
    /** Signs the file as it ends. */
    public val signature: PdfSignature? = null,
) {
    init {
        require(encryption == null || conformance == null) { "PDF/A does not allow encryption" }
        require(tagged || !universalAccessibility) { "PDF/UA needs tagged = true" }
    }
}

/** What a document says of itself. */
public class PdfDocumentMetadata(
    /** Its title. */
    public val title: String? = null,
    /** Who wrote it. */
    public val author: String? = null,
    /** What it is about. */
    public val subject: String? = null,
    /** Words to find it by. */
    public val keywords: List<String> = emptyList(),
    /** The application it was made in. */
    public val creator: String? = null,
    /** Its language, as a BCP 47 tag: `he`, `en-US`. */
    public val language: String? = null,
    /** When it was made. Left out unless given, so that the same calls make the same file. */
    public val creationDate: PdfDate? = null,
    /** What may be done with it: a copyright notice, a licence. */
    public val rights: String? = null,
) {
    init {
        require(language == null || LANGUAGE.matches(language)) { "Not a language tag: $language" }
    }

    private companion object {
        val LANGUAGE = Regex("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*")
    }
}

/** A date and time, with its offset from UTC. */
@Suppress("MagicNumber") // The calendar's.
public class PdfDate(
    /** Four digits. */
    public val year: Int,
    /** 1 to 12. */
    public val month: Int,
    /** 1 to 31. */
    public val day: Int,
    /** 0 to 23. */
    public val hour: Int = 0,
    /** 0 to 59. */
    public val minute: Int = 0,
    /** 0 to 59. */
    public val second: Int = 0,
    /** East of UTC. */
    public val offsetMinutes: Int = 0,
) {
    init {
        require(year in 1..9999 && month in 1..12 && day in 1..daysIn(year, month)) { "Not a date: $year-$month-$day" }
        require(hour in 0..23 && minute in 0..59 && second in 0..59) { "Not a time: $hour:$minute:$second" }
        require(offsetMinutes in -MAX_OFFSET..MAX_OFFSET) { "Not an offset from UTC: $offsetMinutes minutes" }
    }

    private fun two(value: Int): String = value.toString().padStart(2, '0')

    private val sign: String get() = if (offsetMinutes < 0) "-" else "+"
    private val offsetHour: String get() = two(kotlin.math.abs(offsetMinutes) / 60)
    private val offsetMinute: String get() = two(kotlin.math.abs(offsetMinutes) % 60)

    internal val pdf: String
        get() =
            "D:" + year.toString().padStart(4, '0') + two(month) + two(day) + two(hour) + two(minute) + two(second) +
                "$sign$offsetHour'$offsetMinute'"

    internal val iso: String
        get() =
            year.toString().padStart(4, '0') + "-" + two(month) + "-" + two(day) + "T" + two(hour) + ":" + two(minute) +
                ":" +
                two(second) + "$sign$offsetHour:$offsetMinute"

    private companion object {
        const val MAX_OFFSET = 14 * 60

        fun daysIn(
            year: Int,
            month: Int,
        ): Int =
            when (month) {
                2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
                4, 6, 9, 11 -> 30
                else -> 31
            }
    }
}

/** How a reader should first show the document. */
public class PdfViewing(
    /** Pages turn from right to left: Hebrew and Arabic books. */
    public val rightToLeft: Boolean = false,
    /** How pages are laid out; the reader's choice when null. */
    public val layout: PdfPageLayout? = null,
    /** Shows the outline beside the pages. */
    public val showOutline: Boolean = false,
)

/** How a reader lays pages out. */
public enum class PdfPageLayout(
    internal val pdfName: String,
) {
    /** One at a time. */
    SINGLE_PAGE("SinglePage"),

    /** A column, scrolled. */
    ONE_COLUMN("OneColumn"),

    /** Two at a time, the first alone, as in a book. */
    TWO_PAGES("TwoPageRight"),

    /** Two columns, scrolled, the first page alone. */
    TWO_COLUMNS("TwoColumnRight"),
}

/** How page labels are numbered. */
public enum class PdfLabelStyle(
    internal val code: String,
) {
    /** 1, 2, 3. */
    DECIMAL("D"),

    /** i, ii, iii. */
    LOWER_ROMAN("r"),

    /** I, II, III. */
    UPPER_ROMAN("R"),

    /** a, b, c. */
    LOWER_LETTERS("a"),

    /** A, B, C. */
    UPPER_LETTERS("A"),
}
