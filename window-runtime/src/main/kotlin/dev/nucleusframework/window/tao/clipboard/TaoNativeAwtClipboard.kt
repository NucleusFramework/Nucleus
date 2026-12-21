package dev.nucleusframework.window.tao.clipboard

import dev.nucleusframework.internal.nojavadesktop.NoJavaDesktopHooks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.ClipboardOwner
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.logging.Level
import java.util.logging.Logger
import javax.imageio.ImageIO

/** `image/png` as a stream — one of the two flavors AWT itself exposes for a clipboard image. */
internal val PngStreamFlavor: DataFlavor = DataFlavor("image/png; class=java.io.InputStream", "PNG image")

/** Freedesktop file list as raw text, next to [DataFlavor.javaFileListFlavor]. */
internal val UriListFlavor: DataFlavor = DataFlavor("text/uri-list; class=java.lang.String", "File list")

/**
 * An OS clipboard as a `java.awt.datatransfer.Clipboard`, without the AWT
 * toolkit: `Toolkit.getSystemClipboard()` starts it (`WToolkit` /
 * `LWCToolkit`, their threads, the EDT) on the first copy or paste, which a
 * Tao app must never do (see `docs/internals/awt-toolkit-free.md`).
 *
 * A `Clipboard` subclass rather than a bare helper because Compose's own text
 * fields read `Clipboard.awtClipboard` synchronously (paste enablement of the
 * context menu and the text toolbar): handing them this object keeps those
 * reads native too. The class itself is a plain data type, it starts nothing.
 *
 * Implemented by [TaoWindowsAwtClipboard] (Win32), [TaoMacOsAwtClipboard]
 * (NSPasteboard) and [TaoLinuxAwtClipboard] (GTK); all are served by
 * [TaoNativeClipboard].
 *
 * The suspending [readContents] / [write] / [clearContents] are what
 * [TaoNativeClipboard] calls. By default they run the blocking methods (the
 * Win32 clipboard and NSPasteboard answer from any thread); GTK overrides them
 * with asynchronous requests on its own thread, which spin no nested main loop.
 */
internal abstract class TaoNativeAwtClipboard : Clipboard("System") {
    /** A snapshot of the clipboard, or null when it holds nothing this class can serve. */
    abstract override fun getContents(requestor: Any?): Transferable?

    /**
     * Writes every format of [contents] this class knows. False when it carries
     * none of them; a clipboard the OS refuses to write counts as handled (left
     * unchanged, as AWT does).
     */
    abstract fun publish(
        contents: Transferable,
        owner: ClipboardOwner? = null,
    ): Boolean

    /** Empties the clipboard. */
    abstract fun clear()

    /** [getContents] for a coroutine. */
    open suspend fun readContents(): Transferable? = getContents(null)

    /** [publish] for a coroutine; reading a foreign [Transferable] may block, hence IO. */
    open suspend fun write(contents: Transferable): Boolean = withContext(Dispatchers.IO) { publish(contents) }

    /** [clear] for a coroutine. */
    open suspend fun clearContents() {
        withContext(Dispatchers.IO) { clear() }
    }

    @Synchronized
    override fun setContents(
        contents: Transferable?,
        owner: ClipboardOwner?,
    ) {
        if (contents == null) {
            clear()
        } else if (!publish(contents, owner)) {
            logger.log(Level.FINE, "Transferable carries no format the native clipboard is written with here")
        }
    }

    override fun getAvailableDataFlavors(): Array<DataFlavor> = getContents(null)?.transferDataFlavors ?: emptyArray()

    override fun isDataFlavorAvailable(flavor: DataFlavor): Boolean =
        getContents(null)?.isDataFlavorSupported(flavor) == true

    override fun getData(flavor: DataFlavor): Any =
        getContents(null)?.getTransferData(flavor) ?: throw UnsupportedFlavorException(flavor)

    private companion object {
        val logger: Logger = Logger.getLogger(TaoNativeAwtClipboard::class.java.name)
    }
}

/**
 * Process-wide memory of the last entry this process published to one OS
 * clipboard, keyed by the generation its write produced (the Win32 sequence
 * number, the NSPasteboard `changeCount`, the serial of our GTK write while it
 * owns the selection; 0 means unknown and never matches).
 *
 * Compose's `AnnotatedString` flavor is JVM-local and cannot be put on an OS
 * clipboard (AWT cannot either; it keeps the Java object while it owns the
 * clipboard). Handing back the original [Transferable] while the generation is
 * unchanged gives the same result: span styles survive a copy / paste inside
 * the app, and any write by another process ends it.
 *
 * It also delivers [ClipboardOwner.lostOwnership], lazily: on the next read or
 * write after another process replaced our entry.
 */
internal class TaoClipboardOwnership {
    private class Published(
        val clipboard: Clipboard,
        val generation: Long,
        val contents: Transferable,
        val owner: ClipboardOwner?,
    )

    @Volatile
    private var published: Published? = null

    /** Our own entry when the clipboard still holds it ([generation] unchanged), else null. */
    fun published(generation: Long): Transferable? {
        val current = published ?: return null
        if (generation != 0L && current.generation == generation) return current.contents
        lose(current)
        return null
    }

    fun onPublished(
        clipboard: Clipboard,
        generation: Long,
        contents: Transferable,
        owner: ClipboardOwner?,
    ) {
        val previous = published
        published = Published(clipboard, generation, contents, owner)
        if (previous != null &&
            previous.owner !== owner
        ) {
            previous.owner?.lostOwnership(previous.clipboard, previous.contents)
        }
    }

    fun onCleared() {
        published?.let(::lose)
    }

    @Synchronized
    private fun lose(lost: Published) {
        if (published !== lost) return
        published = null
        runCatching { lost.owner?.lostOwnership(lost.clipboard, lost.contents) }
    }
}

/**
 * Everything of a [Transferable] an OS clipboard is written with here, read
 * once from its flavors; each platform publishes it in its own formats
 * (`WindowsClipboardPayload`, `MacOsClipboardPayload`, `LinuxClipboardPayload`).
 */
internal class ClipboardPayload private constructor(
    val text: String?,
    val html: String?,
    val rtf: ByteArray?,
    val image: BufferedImage?,
    val png: ByteArray?,
    val files: List<File>,
) {
    private val isEmpty: Boolean
        get() = listOf(text, html, rtf, image, png).all { it == null } && files.isEmpty()

    companion object {
        /** Null when [contents] carries nothing publishable (only JVM-local flavors, or nothing at all). */
        fun from(contents: Transferable): ClipboardPayload? {
            val text = contents.read(DataFlavor.stringFlavor) as? String
            val html =
                listOf(
                    DataFlavor.allHtmlFlavor,
                    DataFlavor.fragmentHtmlFlavor,
                    DataFlavor.selectionHtmlFlavor,
                    HtmlStringFlavor,
                ).firstNotNullOfOrNull { contents.read(it) as? String }
            val rtf =
                (contents.read(RtfStreamFlavor) as? InputStream)?.use { it.readBytes() }
                    ?: (contents.read(RtfStringFlavor) as? String)?.toByteArray(Charsets.ISO_8859_1)
            val pngStream = (contents.read(PngStreamFlavor) as? InputStream)?.use { it.readBytes() }
            // Without java.desktop (noJavaDesktop prototype) the JDK leaves DataFlavor.imageFlavor
            // null and there is no java.awt.Image to read: images travel as PNG bytes only.
            // The AWT image work lives in AwtClipboardImages: inlined here, ProGuard's stack map
            // frames merge java.awt.Image and BufferedImage, and the verifier loads both to check
            // the method, so the whole class fails without java.desktop even behind the guard.
            val image = if (NoJavaDesktopHooks.isAbsent) null else AwtClipboardImages.read(contents, pngStream)
            val png = pngStream ?: if (image == null) null else AwtClipboardImages.encode(image)
            val files = (contents.read(DataFlavor.javaFileListFlavor) as? List<*>)?.filterIsInstance<File>().orEmpty()
            val payload = ClipboardPayload(text, html, rtf, image, png, files)
            return if (payload.isEmpty) null else payload
        }
    }
}

/** The flavor's data, or null when [this] does not offer it (any more). */
private fun Transferable.read(flavor: DataFlavor): Any? =
    try {
        if (isDataFlavorSupported(flavor)) getTransferData(flavor) else null
    } catch (_: UnsupportedFlavorException) {
        null
    } catch (_: IOException) {
        null
    }

/**
 * The AWT side of [ClipboardPayload.from], kept out of it so that it links without java.desktop
 * (`nucleusOptimization { noJavaDesktop }`); only called when the module is present.
 */
private object AwtClipboardImages {
    fun read(
        contents: Transferable,
        pngStream: ByteArray?,
    ): BufferedImage? =
        (contents.read(DataFlavor.imageFlavor) as? java.awt.Image)?.toBufferedImage()
            ?: pngStream?.let(::decodeImage)

    fun encode(image: BufferedImage): ByteArray? = encodePng(image)

    private fun java.awt.Image.toBufferedImage(): BufferedImage? {
        if (this is BufferedImage) return this
        val width = getWidth(null)
        val height = getHeight(null)
        if (width <= 0 || height <= 0) return null
        return BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).also { target ->
            val graphics = target.createGraphics()
            try {
                graphics.drawImage(this, 0, 0, null)
            } finally {
                graphics.dispose()
            }
        }
    }
}

/** [image] encoded by ImageIO as [format] ("png", "tiff"), or null when it has no writer for it. */
internal fun encodeImage(
    image: BufferedImage,
    format: String,
): ByteArray? =
    if (NoJavaDesktopHooks.isAbsent) {
        null
    } else {
        runCatching {
            ByteArrayOutputStream().use { out ->
                if (ImageIO.write(image, format, out)) out.toByteArray() else null
            }
        }.getOrNull()
    }

/** PNG bytes of [image], or null when ImageIO has no writer for it. */
internal fun encodePng(image: BufferedImage): ByteArray? = encodeImage(image, "png")

/** Decodes PNG (or any ImageIO format: TIFF, BMP, …) bytes. */
internal fun decodeImage(bytes: ByteArray): BufferedImage? =
    if (NoJavaDesktopHooks.isAbsent) null else runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull()
