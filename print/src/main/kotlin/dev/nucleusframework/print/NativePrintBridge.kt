package dev.nucleusframework.print

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.document.PageSize
import dev.nucleusframework.graalvm.annotations.NativeImageAccess
import java.nio.file.Path

private const val LIBRARY_NAME = "nucleus_print"

/** What [NativePrintBridge.showDialog] waits for: a [job] to send or discard, once. */
internal class DialogAnswer(
    val job: Long,
    val sheet: Sheet,
)

// Codes and layouts are mirrored in src/main/native/src/{lib,error}.rs.
@NativeImageAccess(jni = true)
@Suppress("TooManyFunctions") // Each native call and what makes Kotlin of it.
internal object NativePrintBridge {
    private val loaded = NativeLibraryLoader.load(LIBRARY_NAME, NativePrintBridge::class.java)

    val isLoaded: Boolean get() = loaded

    /** Null when the user gave up. */
    @Suppress("MagicNumber", "DestructuringDeclarationWithTooManyEntries") // The layout of the answer.
    fun showDialog(
        title: String,
        parent: PrintParent,
    ): DialogAnswer? {
        val sheet = DoubleArray(5)
        val ranges = arrayOfNulls<String>(1)
        val message = arrayOfNulls<String>(1)
        val handle = (parent as? PrintParent.Windows)?.hwnd ?: 0L
        val portal = (parent as? PrintParent.Linux)?.portalParent
        val job = nativeShowDialog(title, handle, portal, sheet, ranges, message)
        // An address may use its highest bit: errors are small
        if (job in -PrintError.entries.size..-1) throw failure((-job).toInt(), message[0])
        if (job == 0L) return null
        val (width, height, scale, reversed, parity) = sheet
        val chosen =
            Sheet(
                PageSize(width.toFloat(), height.toFloat()),
                scale.toFloat(),
                reversed != 0.0,
                Parity.entries[parity.toInt()],
                parseRanges(ranges[0].orEmpty()),
            )
        return DialogAnswer(job, chosen)
    }

    /** `0-2,4-4`. */
    private fun parseRanges(text: String): List<IntRange> =
        text.split(',').filter { it.isNotEmpty() }.map { range ->
            range.substringBefore('-').toUInt().clamped()..range.substringAfter('-').toUInt().clamped()
        }

    private fun UInt.clamped(): Int = minOf(this, Int.MAX_VALUE.toUInt()).toInt()

    fun send(
        job: Long,
        file: Path,
    ) {
        val message = arrayOfNulls<String>(1)
        val code = nativeSend(job, file.toString(), message)
        if (code != 0) throw failure(code, message[0])
    }

    fun discard(job: Long): Unit = nativeDiscard(job)

    /** False when the user gave up. */
    fun printPdf(
        title: String,
        file: Path,
        nsWindow: Long,
        scaling: PrintScaling,
    ): Boolean {
        val message = arrayOfNulls<String>(1)
        val code = nativePrintPdf(title, file.toString(), nsWindow, scaling.ordinal, message)
        if (code > 0) throw failure(code, message[0])
        return code == 0
    }

    /** The native codes are the [PrintError] ordinals plus one. */
    private fun failure(
        code: Int,
        message: String?,
    ) = PrintException(PrintError.entries.getOrElse(code - 1) { PrintError.Platform }, message)

    @JvmStatic
    external fun nativeIsAvailable(): Boolean

    @Suppress("LongParameterList")
    @JvmStatic
    private external fun nativeShowDialog(
        title: String,
        parentHandle: Long,
        parentPortal: String?,
        sheet: DoubleArray,
        ranges: Array<String?>,
        message: Array<String?>,
    ): Long

    @JvmStatic
    private external fun nativeSend(
        job: Long,
        path: String,
        message: Array<String?>,
    ): Int

    @JvmStatic
    private external fun nativeDiscard(job: Long)

    @JvmStatic
    private external fun nativePrintPdf(
        title: String,
        path: String,
        window: Long,
        scaling: Int,
        message: Array<String?>,
    ): Int
}
