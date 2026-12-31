package dev.nucleusframework.lab.probes.input.clipboard

import androidx.compose.runtime.Immutable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.asAwtTransferable
import dev.nucleusframework.internal.nojavadesktop.NoJavaDesktopHooks
import dev.nucleusframework.lab.core.LabPaths
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.ImageInfo
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import org.jetbrains.skia.Image as SkiaImage

/**
 * Whether the runtime has `java.desktop` (AWT): without it (`nucleusOptimization { noJavaDesktop }`)
 * `DataFlavor.imageFlavor` is null and there is no `java.awt.Image`, so images travel as PNG bytes.
 */
private val hasJavaDesktop: Boolean get() = !NoJavaDesktopHooks.isAbsent

/** `image/png` as an `InputStream`, what Nucleus' native clipboards publish and read. */
private val PngFlavor = DataFlavor("image/png; class=java.io.InputStream")

/** What the clipboard holds, read flavor by flavor. */
@Immutable
data class ClipboardContent(
    val mimeTypes: List<String>,
    val text: String?,
    val html: String?,
    val files: List<String>,
    val imageSize: String?,
    val errors: List<String>,
) {
    val isEmpty: Boolean get() = mimeTypes.isEmpty()
}

enum class Payload { Text, Html, Image, Files }

/**
 * Port over the Compose [Clipboard] the window provides: on Linux Nucleus routes it through
 * GTK (#582), elsewhere it is the AWT-backed one. It only exists inside a composition, so the
 * probe binds it to the ViewModel while visible.
 */
interface ClipboardPort {
    suspend fun read(): ClipboardContent

    suspend fun write(
        payload: Payload,
        text: String,
    )
}

@OptIn(ExperimentalComposeUiApi::class)
class ComposeClipboardPort(
    private val clipboard: Clipboard,
) : ClipboardPort {
    override suspend fun read(): ClipboardContent {
        val transferable =
            clipboard.getClipEntry()?.asAwtTransferable
                ?: return ClipboardContent(emptyList(), null, null, emptyList(), null, emptyList())
        return readTransferable(transferable)
    }

    override suspend fun write(
        payload: Payload,
        text: String,
    ) {
        val transferable =
            when (payload) {
                Payload.Text -> Flavored(mapOf(DataFlavor.stringFlavor to text))
                Payload.Html ->
                    Flavored(
                        mapOf(
                            DataFlavor("text/html;class=java.lang.String") to "<b>$text</b> <i>(rich)</i>",
                            DataFlavor.stringFlavor to "$text (rich)",
                        ),
                    )
                Payload.Image ->
                    if (hasJavaDesktop) {
                        Flavored(mapOf(DataFlavor.imageFlavor to AwtImages.gradient()))
                    } else {
                        Flavored(mapOf(PngFlavor to gradientPng()))
                    }
                Payload.Files ->
                    Flavored(
                        mapOf(
                            DataFlavor.javaFileListFlavor to
                                listOf(LabPaths.scratchFile("clipboard.txt", text).toFile()),
                        ),
                    )
            }
        clipboard.setClipEntry(ClipEntry(transferable))
    }
}

internal fun readTransferable(transferable: Transferable): ClipboardContent {
    val errors = mutableListOf<String>()
    val flavors = runCatching { transferable.transferDataFlavors.toList() }.getOrDefault(emptyList())

    fun <T> read(
        flavor: DataFlavor,
        map: (Any) -> T,
    ): T? =
        if (flavors.none { it.match(flavor) }) {
            null
        } else {
            runCatching { map(transferable.getTransferData(flavor)) }
                .onFailure {
                    errors +=
                        "${flavor.mimeType.substringBefore(';')}: ${it::class.simpleName} ${it.message.orEmpty()}"
                }.getOrNull()
        }
    val htmlFlavor =
        flavors.firstOrNull {
            it.mimeType.startsWith("text/html") &&
                it.representationClass == String::class.java
        }
    return ClipboardContent(
        mimeTypes = flavors.map { it.mimeType.substringBefore(';') }.distinct(),
        text = read(DataFlavor.stringFlavor) { it as String },
        html = htmlFlavor?.let { f -> read(f) { it as String } },
        files =
            read(
                DataFlavor.javaFileListFlavor,
            ) { data -> (data as List<*>).map { (it as File).absolutePath } }.orEmpty(),
        imageSize =
            if (hasJavaDesktop) {
                read(DataFlavor.imageFlavor, AwtImages::size)
            } else {
                read(PngFlavor) { data ->
                    SkiaImage
                        .makeFromEncoded(
                            (data as InputStream).use { it.readBytes() },
                        ).let { "${it.width}×${it.height}" }
                }
            },
        errors = errors,
    )
}

/** A transferable serving exactly the given flavors. */
private class Flavored(
    private val data: Map<DataFlavor, Any>,
) : Transferable {
    override fun getTransferDataFlavors(): Array<DataFlavor> = data.keys.toTypedArray()

    override fun isDataFlavorSupported(flavor: DataFlavor?): Boolean = data.keys.any { it.match(flavor) }

    // A stream flavor gets a fresh stream per read: the clipboard may read a flavor more than once.
    override fun getTransferData(flavor: DataFlavor?): Any =
        when (val value = data.entries.firstOrNull { it.key.match(flavor) }?.value) {
            null -> throw UnsupportedFlavorException(flavor)
            is ByteArray -> ByteArrayInputStream(value)
            else -> value
        }
}

/**
 * The AWT images of the probe, in an object of their own: without java.desktop the verifier must
 * never meet a `BufferedImage` in a class the probe loads (`nucleusOptimization { noJavaDesktop }`).
 */
private object AwtImages {
    fun size(image: Any): String = (image as java.awt.Image).let { "${it.getWidth(null)}×${it.getHeight(null)}" }

    fun gradient(): Any {
        val image = BufferedImage(64, 32, BufferedImage.TYPE_INT_ARGB)
        for (x in 0 until 64) {
            for (y in 0 until 32) {
                image.setRGB(
                    x,
                    y,
                    (0xFF shl 24) or (x * 4 shl 16) or (y * 8 shl 8) or 0xC0,
                )
            }
        }
        return image
    }
}

/** The same gradient as [AwtImages.gradient], encoded as PNG by Skia (no AWT). */
private fun gradientPng(): ByteArray {
    val width = 64
    val height = 32
    val pixels = ByteArray(width * height * 4)
    for (y in 0 until height) {
        for (x in 0 until width) {
            val i = (y * width + x) * 4
            // N32 is BGRA on little-endian hosts.
            pixels[i] = 0xC0.toByte()
            pixels[i + 1] = (y * 8).toByte()
            pixels[i + 2] = (x * 4).toByte()
            pixels[i + 3] = 0xFF.toByte()
        }
    }
    val image = SkiaImage.makeRaster(ImageInfo.makeN32(width, height, ColorAlphaType.OPAQUE), pixels, width * 4)
    return checkNotNull(image.encodeToData(EncodedImageFormat.PNG)) { "PNG encoding failed" }.bytes
}
