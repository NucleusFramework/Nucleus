# libnucleus_pdfium calls these back through JNI (the PDFium callback trampolines and the
# forwarders): nothing in Kotlin references the callback entry points, so keep them all.
-keep class dev.nucleusframework.pdfium.PdfiumCallbackJni {
    static *;
}
-keep class dev.nucleusframework.pdfium.PdfiumJni {
    static native <methods>;
}
-keep class dev.nucleusframework.pdfium.PdfiumMemory {
    native <methods>;
}
