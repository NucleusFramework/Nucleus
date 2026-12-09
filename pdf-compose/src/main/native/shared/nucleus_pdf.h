/*
 * NucleusPdf: the C API the common Kotlin PDF document binds to on every PDFium-backed
 * platform (JVM desktop and Android through JNI forwarders, iOS through @SymbolName).
 *
 * Boundary rules, shared by every platform because no glue adapts widths on iOS:
 *  - fixed-width types only (no size_t, no long), no 8- or 16-bit parameters;
 *  - every pointer, handle included, crosses as a 64-bit integer on the Kotlin side;
 *  - no struct by value: results go through caller-provided arrays;
 *  - text is returned as UTF-16 code units, which Kotlin turns into a String as is.
 *
 * Nothing here is thread-safe: PDFium (and the FreeType instance it shares between
 * documents) must only ever be called from one thread at a time.
 */
#ifndef NUCLEUS_PDF_H
#define NUCLEUS_PDF_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#if defined(_WIN32)
#define NUCLEUS_PDF_API
#else
#define NUCLEUS_PDF_API __attribute__((visibility("default")))
#endif

/* Render flags for NucleusPdf_renderPage. */
#define NUCLEUS_PDF_RENDER_ANNOTATIONS 0x01 /* annotations + form widgets (signatures, fields) */
#define NUCLEUS_PDF_RENDER_RGBA 0x02        /* write R,G,B,A instead of B,G,R,A */

/* Error codes, PDFium's FPDF_ERR_* values plus our own. */
#define NUCLEUS_PDF_ERR_SUCCESS 0
#define NUCLEUS_PDF_ERR_UNKNOWN 1
#define NUCLEUS_PDF_ERR_FILE 2
#define NUCLEUS_PDF_ERR_FORMAT 3
#define NUCLEUS_PDF_ERR_PASSWORD 4
#define NUCLEUS_PDF_ERR_SECURITY 5
#define NUCLEUS_PDF_ERR_PAGE 6
#define NUCLEUS_PDF_ERR_OUT_OF_MEMORY 100

/** Allocates [size] zeroed bytes (calloc). Returns 0 on failure. */
NUCLEUS_PDF_API void* NucleusPdf_alloc(int32_t size);

/** Frees memory from NucleusPdf_alloc. Accepts 0. */
NUCLEUS_PDF_API void NucleusPdf_free(void* ptr);

/**
 * Opens a document from [size] bytes at [data], which are copied: the caller may free them
 * on return. [password] is a NUL-terminated UTF-8 string or 0. Returns 0 on failure and
 * stores the error code in *[outError].
 */
NUCLEUS_PDF_API void* NucleusPdf_openDocument(const void* data, int32_t size, const char* password, int32_t* outError);

/** Closes a document and everything it owns. Every page must be closed first. */
NUCLEUS_PDF_API void NucleusPdf_closeDocument(void* doc);

NUCLEUS_PDF_API int32_t NucleusPdf_pageCount(void* doc);

/**
 * Copies the metadata value for [tag] ("Title", "Author", …, NUL-terminated ASCII) into [out]
 * as UTF-16 without terminator, up to [capacity] units. Returns the full length in units.
 */
NUCLEUS_PDF_API int32_t NucleusPdf_metaText(void* doc, const char* tag, uint16_t* out, int32_t capacity);

/** Loads page [index]. Returns 0 if the page cannot be loaded. */
NUCLEUS_PDF_API void* NucleusPdf_loadPage(void* doc, int32_t index);

NUCLEUS_PDF_API void NucleusPdf_closePage(void* page);

NUCLEUS_PDF_API float NucleusPdf_pageWidth(void* page);

NUCLEUS_PDF_API float NucleusPdf_pageHeight(void* page);

/**
 * Renders [page] on a white background into [width] × [height] pixels at [pixels], [stride]
 * bytes per row, 4 bytes per pixel (B,G,R,A unless NUCLEUS_PDF_RENDER_RGBA). Returns 1 on
 * success.
 */
NUCLEUS_PDF_API int32_t NucleusPdf_renderPage(
    void* page, void* pixels, int32_t width, int32_t height, int32_t stride, int32_t flags);

/** Number of characters on the page (generated spaces and line breaks included). */
NUCLEUS_PDF_API int32_t NucleusPdf_charCount(void* page);

/**
 * Copies up to [capacity] UTF-16 units of the page text into [out] ([out] may be NULL) and
 * returns the text's full length in units: a character outside the BMP counts twice, so the
 * length can exceed NucleusPdf_charCount.
 */
NUCLEUS_PDF_API int32_t NucleusPdf_pageText(void* page, uint16_t* out, int32_t capacity);

/**
 * Fills, for up to [capacity] characters, [codepoints] with the Unicode value and [boxes]
 * with 4 floats (left, bottom, right, top, in page points). Returns the characters written.
 */
NUCLEUS_PDF_API int32_t NucleusPdf_charBoxes(void* page, int32_t* codepoints, float* boxes, int32_t capacity);

/** Number of line-level text rectangles on the page. */
NUCLEUS_PDF_API int32_t NucleusPdf_textRectCount(void* page);

/** Writes rect [index] as 4 floats (left, bottom, right, top) into [box]. Returns 1 on success. */
NUCLEUS_PDF_API int32_t NucleusPdf_textRect(void* page, int32_t index, float* box);

/**
 * Copies the text inside rect [index] into [out] as UTF-16, up to [capacity] units.
 * Returns the full length in units.
 */
NUCLEUS_PDF_API int32_t NucleusPdf_textRectText(void* page, int32_t index, uint16_t* out, int32_t capacity);

/**
 * Collects the page's clickable links: link annotations first, then one entry per rect of
 * every URL or e-mail address PDFium detects in the text. Returns their number; the entries
 * stay readable until the page is closed.
 */
NUCLEUS_PDF_API int32_t NucleusPdf_linkCount(void* page);

/**
 * Writes link [index]: 4 floats into [box] (left, bottom, right, top), the 0-based GoTo page
 * or -1 into *[destPage], and 1 into *[isWeb] when it was detected in the text.
 * Returns 1 on success.
 */
NUCLEUS_PDF_API int32_t NucleusPdf_link(void* page, int32_t index, float* box, int32_t* destPage, int32_t* isWeb);

/** Copies the URI of link [index] as UTF-16, up to [capacity] units. Returns its full length (0: none). */
NUCLEUS_PDF_API int32_t NucleusPdf_linkUri(void* page, int32_t index, uint16_t* out, int32_t capacity);

#ifdef __cplusplus
}
#endif

#endif /* NUCLEUS_PDF_H */
