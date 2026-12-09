package dev.nucleusframework.pdfium

/**
 * The PDFium library behind every function of this package (`FPDF_*`, `FPDFText_*`, `FORM_*`,
 * …), which are PDFium's own C functions, generated from its headers: names, parameters and
 * documentation are PDFium's. Pointers and handles are `Long`s (0 is NULL), and memory for
 * buffers and out-parameters comes from [PdfiumMemory].
 *
 * PDFium is not thread-safe: call it from one thread at a time, and only once [ensureLoaded]
 * returned. `FPDF_InitLibrary` is still yours to call, once, before anything else.
 */
public expect object PdfiumLibrary {
    /**
     * Loads the native library once (JVM: `nucleus_pdfium` and the `pdfium` beside it; Android:
     * the `pdfium-android` AAR's). A no-op on iOS, where PDFium is linked in. On js, checks that
     * [PdfiumWasm.install] ran. Throws [IllegalStateException] when PDFium is not available.
     */
    public fun ensureLoaded()
}
