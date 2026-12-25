package dev.nucleusframework.print

import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.document.DocumentOutput
import dev.nucleusframework.document.DocumentWriter
import dev.nucleusframework.document.InternalNucleusDocumentApi
import dev.nucleusframework.document.PageCanvas
import dev.nucleusframework.document.PdfWriter
import dev.nucleusframework.document.pdfForSheets
import dev.nucleusframework.document.xpsForSheets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** One call of [PrintDialog.print]. Everything here blocks. */
@OptIn(InternalNucleusDocumentApi::class)
internal class PrintJob(
    private val title: String,
    private val parent: PrintParent,
    private val scaling: PrintScaling,
    private val document: DocumentWriter<PageCanvas>.() -> Unit,
) {
    /** The document, then the dialog with its preview. */
    fun printPreviewed(scope: CoroutineScope): PrintResult =
        withFile(".pdf") { file ->
            write(file) { PdfWriter(it).also(document) }
            scope.ensureActive()
            val isPrinted =
                NativePrintBridge.printPdf(
                    title,
                    file,
                    (parent as? PrintParent.MacOs)?.nsWindow ?: 0L,
                    scaling,
                )
            if (isPrinted) PrintResult.Printed else PrintResult.Canceled
        }

    /** The dialog, then the document on the paper it gave. */
    fun printAnswered(scope: CoroutineScope): PrintResult {
        val answer = NativePrintBridge.showDialog(title, parent) ?: return PrintResult.Canceled
        var isSent = false
        try {
            scope.ensureActive()
            val isWindows = Platform.Current == Platform.Windows
            val sheets = ChosenSheets(answer.sheet, scaling, turnsSheets = !isWindows)
            withFile(if (isWindows) ".xps" else ".pdf") { file ->
                write(file) { output ->
                    val writer = if (isWindows) xpsForSheets(output, sheets) else pdfForSheets(output, sheets)
                    writer.document()
                    if (writer.pageCount > 0 && sheets.isEmpty(writer.pageCount)) {
                        throw PrintException(
                            PrintError.NoPages,
                            "The document has ${writer.pageCount} pages, not the ones asked for",
                        )
                    }
                    writer
                }
                scope.ensureActive()
                isSent = true
                NativePrintBridge.send(answer.job, file)
            }
        } finally {
            if (!isSent) NativePrintBridge.discard(answer.job)
        }
        return PrintResult.Printed
    }

    private fun write(
        file: Path,
        write: (DocumentOutput) -> DocumentWriter<PageCanvas>,
    ) = wrapped {
        Files.newOutputStream(file).buffered().use { stream ->
            write(DocumentOutput(stream::write)).finish()
        }
    }

    /** For the user's eyes: the default permissions of a temporary file are its owner's alone. */
    private inline fun <T> withFile(
        suffix: String,
        block: (Path) -> T,
    ): T {
        val file = wrapped { Files.createTempFile("nucleus-print", suffix) }
        // An app may quit with its dialog open
        file.toFile().deleteOnExit()
        try {
            return block(file)
        } finally {
            Files.deleteIfExists(file)
        }
    }

    private inline fun <T> wrapped(block: () -> T): T =
        try {
            block()
        } catch (e: IOException) {
            throw PrintException(PrintError.Io, e.message, e)
        }
}
