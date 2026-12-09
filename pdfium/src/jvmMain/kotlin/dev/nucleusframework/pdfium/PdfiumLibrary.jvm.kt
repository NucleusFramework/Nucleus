package dev.nucleusframework.pdfium

import dev.nucleusframework.core.runtime.NativeLibraryLoader

/**
 * Loads `nucleus_pdfium` with the bblanchon PDFium library it links as a sidecar: both are
 * extracted into one directory, where the dynamic linker finds PDFium (`@loader_path`,
 * `$ORIGIN`, or the preload in `JNI_OnLoad` on Windows).
 */
public actual object PdfiumLibrary {
    private val pdfiumFileName: String by lazy {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        when {
            os.contains("win") -> "pdfium.dll"
            os.contains("mac") -> "libpdfium.dylib"
            else -> "libpdfium.so"
        }
    }

    private val loaded: Boolean by lazy {
        NativeLibraryLoader.load("nucleus_pdfium", PdfiumLibrary::class.java, sidecarFiles = listOf(pdfiumFileName))
    }

    /** Loads the libraries once; fails when none ships for this platform. */
    public actual fun ensureLoaded() {
        check(loaded) { "The nucleus_pdfium native library is not available for this platform" }
    }
}
