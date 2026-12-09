package dev.nucleusframework.pdf.internal

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import org.jetbrains.skia.Pixmap

internal actual fun pixelAddress(pixmap: Pixmap): Long = pixmap.addr

/**
 * Loads `nucleus_pdf` with the bblanchon PDFium library it links as a sidecar: both are
 * extracted into one directory, where the dynamic linker finds PDFium (`@loader_path`,
 * `$ORIGIN`, or the preload in `JNI_OnLoad` on Windows).
 */
internal actual object PdfiumLibrary {
    private val pdfiumFileName: String by lazy {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        when {
            os.contains("win") -> "pdfium.dll"
            os.contains("mac") -> "libpdfium.dylib"
            else -> "libpdfium.so"
        }
    }

    private val loaded: Boolean by lazy {
        NativeLibraryLoader.load("nucleus_pdf", PdfiumLibrary::class.java, sidecarFiles = listOf(pdfiumFileName))
    }

    actual fun ensureLoaded() {
        check(loaded) { "The nucleus_pdf native library is not available for this platform" }
    }
}
