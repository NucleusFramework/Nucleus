package dev.nucleusframework.pdfium

/** `libnucleus_pdfium.so` and `libpdfium.so` ship in the pdfium-android AAR. */
public actual object PdfiumLibrary {
    private val loaded: Unit by lazy { System.loadLibrary("nucleus_pdfium") }

    /** Loads `libnucleus_pdfium.so` (which pulls `libpdfium.so`) once. */
    public actual fun ensureLoaded(): Unit = loaded
}
