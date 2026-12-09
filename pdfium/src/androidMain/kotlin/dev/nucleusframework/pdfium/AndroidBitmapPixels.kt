package dev.nucleusframework.pdfium

import android.graphics.Bitmap

/**
 * The pixel memory of an `ARGB_8888` [Bitmap] (laid out R,G,B,A), for `FPDFBitmap_CreateEx`
 * with `FPDF_REVERSE_BYTE_ORDER` rendering: PDFium draws into the bitmap with no copy.
 */
public object AndroidBitmapPixels {
    /** `AndroidBitmap_lockPixels`: the pixels' address, or 0 (not `ARGB_8888`, or refused). */
    public fun lock(bitmap: Bitmap): Long {
        PdfiumLibrary.ensureLoaded()
        return nLock(bitmap)
    }

    /** `AndroidBitmap_unlockPixels`, once PDFium is done with the address [lock] gave. */
    public fun unlock(bitmap: Bitmap): Unit = nUnlock(bitmap)

    @JvmStatic private external fun nLock(bitmap: Bitmap): Long

    @JvmStatic private external fun nUnlock(bitmap: Bitmap)
}
