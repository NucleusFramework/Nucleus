@file:Suppress("MagicNumber")

@file:OptIn(ExperimentalForeignApi::class)

package dev.nucleusframework.mediaplayer.ios

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.nucleusframework.mediaplayer.AudioMode
import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import dev.nucleusframework.mediaplayer.MediaDownloads
import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.RandomAccessSource
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import dev.nucleusframework.mediaplayer.engine.demuxed.DemuxedContainers
import dev.nucleusframework.mediaplayer.engine.demuxed.DemuxedPlaybackSession
import dev.nucleusframework.mediaplayer.engine.demuxed.SourceException
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import platform.AVFoundation.AVSampleBufferDisplayLayer
import platform.AVFoundation.enqueueSampleBuffer
import platform.AVFoundation.flushAndRemoveImage
import platform.CoreFoundation.CFRelease
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferRetain
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSLock
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.NSURLSession
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.setValue
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.posix.O_RDONLY
import platform.posix.close
import platform.posix.memcpy
import platform.posix.open
import platform.posix.pread

/**
 * What the surface of a demuxed session shows: an `AVSampleBufferDisplayLayer` the renderer
 * enqueues each frame into, at the moment it is due. The last frame is kept for read-back.
 */
@InternalMediaPlayerApi
public class IosSampleVideoOutput internal constructor() {
    /** The layer the frames go to; the surface hosts it. */
    public val layer: AVSampleBufferDisplayLayer = AVSampleBufferDisplayLayer()

    /** The video's size in pixels once a frame was shown, else null. */
    public var videoSize: Pair<Int, Int>? by mutableStateOf(null)
        private set

    private val lock = NSLock()
    private var last: CVPixelBufferRef? = null

    /** The frame shown last, retained (the caller releases it), or null. For the conformance read-back. */
    public fun copyLastFrame(): CVPixelBufferRef? {
        lock.lock()
        try {
            return last?.also { CVPixelBufferRetain(it) }
        } finally {
            lock.unlock()
        }
    }

    internal fun show(
        frame: CVPixelBufferRef,
        sample: CMSampleBufferRef?,
    ) {
        if (sample != null) {
            layer.enqueueSampleBuffer(sample)
            CFRelease(sample)
        }
        CVPixelBufferRetain(frame)
        lock.lock()
        val previous = last
        last = frame
        lock.unlock()
        previous?.let(::CVPixelBufferRelease)
        val size = CVPixelBufferGetWidth(frame).toInt() to CVPixelBufferGetHeight(frame).toInt()
        if (videoSize != size) videoSize = size
    }

    internal fun clear() {
        lock.lock()
        val previous = last
        last = null
        lock.unlock()
        previous?.let(::CVPixelBufferRelease)
        layer.flushAndRemoveImage()
    }
}

/** iOS, for the containers AVPlayer refuses: demuxed in Kotlin, decoded by VideoToolbox and AudioToolbox. */
internal class IosDemuxedEngine(
    private val audioMode: AudioMode,
    private val audioOnly: Boolean,
) : PlaybackEngine {
    override fun open(
        item: MediaItem,
        listener: SessionListener,
    ): PlaybackSession {
        configureAudioSession(audioMode)
        val output = if (audioOnly) null else IosSampleVideoOutput()
        return DemuxedPlaybackSession(
            item = item,
            listener = listener,
            audioOnly = audioOnly,
            openSource = IosDemuxedSources::open,
            rendererFactory = { IosSampleRenderer(it, output) },
            ioDispatcher = Dispatchers.IO,
            videoOutput = output,
        )
    }
}

/** The bytes of iOS media items for [DemuxedPlaybackSession]. */
internal object IosDemuxedSources {
    private fun resolve(item: MediaItem): String = MediaDownloads.storedUri(item.uri) ?: item.uri

    private fun isHttp(uri: String) = uri.startsWith("http://", true) || uri.startsWith("https://", true)

    /** Opens [item]: a stored download, a local file or an HTTP(S) URL. Blocking; throws [SourceException]. */
    fun open(item: MediaItem): RandomAccessSource {
        val uri = resolve(item)
        if (isHttp(uri)) return HttpSource(uri, item.headers).also { it.open() }
        val path =
            IosPlaybackSession.toUrl(uri)?.path
                ?: throw SourceException(SessionErrorKind.Source, "Not a URL or a path: $uri")
        if (!NSFileManager.defaultManager.fileExistsAtPath(
                path,
            )
        ) {
            throw SourceException(SessionErrorKind.Source, "No such file: $path")
        }
        return FileSource(path)
    }

    /** Whether [item] is one of [DemuxedContainers], by its extension or, for a local file, its first bytes. */
    fun routes(item: MediaItem): Boolean {
        val uri = resolve(item)
        if (DemuxedContainers.hasExtension(uri)) return true
        if (isHttp(uri)) return false
        val path = IosPlaybackSession.toUrl(uri)?.path ?: return false
        if (!NSFileManager.defaultManager.fileExistsAtPath(path)) return false
        val source = runCatching { FileSource(path) }.getOrNull() ?: return false
        val head = ByteArray(DemuxedContainers.MAGIC_LENGTH)
        val n = runCatching { source.read(0, head, 0, head.size) }.getOrDefault(0)
        source.close()
        return n == head.size && DemuxedContainers.hasMagic(head)
    }
}

private class FileSource(
    path: String,
) : RandomAccessSource {
    private val fd = open(path, O_RDONLY)
    override val length: Long =
        (NSFileManager.defaultManager.attributesOfItemAtPath(path, null)?.get("NSFileSize") as? Number)?.toLong()
            ?: C.LENGTH_UNSET

    init {
        if (fd < 0) throw SourceException(SessionErrorKind.Source, "Cannot open $path")
    }

    override fun read(
        position: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (length == 0) return 0
        val n = buffer.usePinned { pread(fd, it.addressOf(offset), length.convert(), position) }
        return if (n <= 0) C.RESULT_END_OF_INPUT else n.toInt()
    }

    override fun close() {
        close(fd)
    }
}

/** HTTP(S) read in blocks of [BLOCK] bytes with range requests, the last block kept. */
private class HttpSource(
    private val url: String,
    private val headers: Map<String, String>,
) : RandomAccessSource {
    override var length: Long = C.LENGTH_UNSET
        private set

    private var blockStart = -1L
    private var block = ByteArray(0)
    private val session = NSURLSession.sharedSession

    fun open() {
        fetch(0)
    }

    @Suppress("ThrowsCount")
    private fun fetch(start: Long) {
        val nsUrl = NSURL.URLWithString(url) ?: throw SourceException(SessionErrorKind.Source, "Bad URL: $url")
        val request = NSMutableURLRequest(uRL = nsUrl)
        headers.forEach { (k, v) -> request.setValue(v, forHTTPHeaderField = k) }
        request.setValue("bytes=$start-${start + BLOCK - 1}", forHTTPHeaderField = "Range")
        val done = dispatch_semaphore_create(0)
        var body: NSData? = null
        var status = -1L
        var total = -1L
        var failure: String? = null
        session
            .dataTaskWithRequest(request) { data, response, error ->
                body = data
                (response as? NSHTTPURLResponse)?.let { r ->
                    status = r.statusCode
                    val range = r.allHeaderFields["Content-Range"] as? String
                    total = range?.substringAfterLast('/')?.toLongOrNull() ?: r.expectedContentLength
                }
                failure = error?.localizedDescription
                dispatch_semaphore_signal(done)
            }.resume()
        dispatch_semaphore_wait(done, DISPATCH_TIME_FOREVER)
        failure?.let { throw SourceException(SessionErrorKind.Network, "Cannot reach $url: $it") }
        if (status !in 200L..299L) throw SourceException(SessionErrorKind.Source, "HTTP $status for $url")
        val data = body ?: NSData()
        val bytes = ByteArray(data.length.toInt())
        if (bytes.isNotEmpty()) bytes.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) }
        // A server ignoring the range answers 200 with the whole file from 0.
        if (status == 200L) {
            blockStart = 0
            length = bytes.size.toLong()
        } else {
            blockStart = start
            if (total >= 0) length = total
        }
        block = bytes
    }

    override fun read(
        position: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (this.length >= 0 && position >= this.length) return C.RESULT_END_OF_INPUT
        if (position < blockStart || position >= blockStart + block.size) {
            fetch(position)
            if (position < blockStart || position >= blockStart + block.size) return C.RESULT_END_OF_INPUT
        }
        val from = (position - blockStart).toInt()
        val n = minOf(length, block.size - from)
        block.copyInto(buffer, offset, from, from + n)
        return n
    }

    override fun close() = Unit

    companion object {
        private const val BLOCK = 512L * 1024
    }
}
