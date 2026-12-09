package dev.nucleusframework.pdfium

/** The C symbol an `external fun` binds to: `@SymbolName` on Kotlin/Native, absent on the JVM. */
@OptIn(ExperimentalMultiplatform::class)
@OptionalExpectation
internal expect annotation class ExternalSymbolName(
    val name: String,
)
