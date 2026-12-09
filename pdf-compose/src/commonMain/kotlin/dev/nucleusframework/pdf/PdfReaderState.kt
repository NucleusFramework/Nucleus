package dev.nucleusframework.pdf

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import dev.nucleusframework.pdf.internal.renderImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * State of a PDF reader: the open document, its page count, metadata and error, and the render
 * caches its composables draw from. Create it with [rememberPdfReaderState] and load a document
 * with [open].
 */
@Stable
public class PdfReaderState internal constructor(
    cacheBytes: Long = DEFAULT_CACHE_BYTES,
    thumbnailCacheBytes: Long = DEFAULT_THUMBNAIL_CACHE_BYTES,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val openMutex = Mutex()
    private val cacheMutex = Mutex()
    private val thumbCacheMutex = Mutex()

    // Reader-page cache: full-quality renders at viewport width. Sized for a handful of
    // big bitmaps (±2 prefetch around the visible page).
    private val cache = PdfRenderCache(cacheBytes)

    // Thumbnail cache: small preview renders for the sidebar/strip. Kept separate so that
    // scrolling the thumbnail list doesn't evict reader-page bitmaps (and vice-versa).
    private val thumbCache = PdfRenderCache(thumbnailCacheBytes)
    private var document: PdfDocument? = null

    // Set under openMutex by dispose(): no document may be opened afterwards, or nothing
    // would ever close it.
    private var disposed = false

    /** Number of pages of the open document, 0 when none is open. */
    public var pageCount: Int by mutableStateOf(0)
        private set

    /** Whether [open] is in progress. */
    public var isLoading: Boolean by mutableStateOf(false)
        private set

    /** Why the last [open] failed, or null. */
    public var error: PdfError? by mutableStateOf(null)
        private set

    /** Document information of the open document. */
    public var metadata: PdfMetadata by mutableStateOf(PdfMetadata())
        private set

    /** Render scale multiplier applied to point-sized dimensions (1f = 72dpi). */
    public var renderScale: Float by mutableStateOf(1f)

    /** The open document, for everything this state does not wrap; null when none is open. */
    public val pdfDocument: PdfDocument? get() = document

    /** The outline (table of contents) of the open document, read when it was opened. */
    public var outline: List<PdfBookmark> by mutableStateOf(emptyList())
        private set

    /** The matches of the last [search], in reading order; [PdfReader] highlights them. */
    public var searchResults: List<PdfSearchMatch> by mutableStateOf(emptyList())
        private set

    /** [searchResults] by page, grouped once per search rather than filtered by every page on every frame. */
    internal var searchResultsByPage: Map<Int, List<PdfSearchMatch>> by mutableStateOf(emptyMap())
        private set

    /** The index in [searchResults] of the current match ([PdfReader] scrolls to it), or -1. */
    public var currentSearchResult: Int by mutableStateOf(-1)
        private set

    /** The page [goToPage] asked for, which [PdfReader] scrolls to; -1 when none is pending. */
    public var requestedPage: Int by mutableStateOf(-1)
        private set

    /** The focused form field, as (page, annotation index), or null. */
    public var focusedFormField: Pair<Int, Int>? by mutableStateOf(null)
        private set

    /** Whether the document was edited (form values, annotations, pages) since it was opened. */
    public var isModified: Boolean by mutableStateOf(false)
        private set

    /** Bumped per page when its pixels change (form input, annotations), so it renders again. */
    private val pageRevisions = mutableStateMapOf<Int, Int>()

    /**
     * Bumped per page when more than its pixels changed ([edit]: annotations, text, links), so
     * its text, links and form widgets are read again too. Typing in a form field changes
     * pixels only: reading the rest again on every key was wasted work.
     */
    private val pageContentRevisions = mutableStateMapOf<Int, Int>()

    /** Renders running, by page and width bucket, so two requests for one render share it. */
    private val rendersInFlight = HashMap<PdfRenderCache.Key, CompletableDeferred<RenderOutcome>>()

    /** Per page, bumped by [invalidatePage] under [cacheMutex]: a render started before is stale. */
    private val renderGenerations = HashMap<Int, Int>()

    /** Bumped when every render is dropped ([clearRenders]), under [cacheMutex]. */
    private var renderEpoch = 0

    /** What a render of [pageIndex] must still match to be cached (under [cacheMutex]). */
    private fun renderGeneration(pageIndex: Int): Long =
        (renderEpoch.toLong() shl Int.SIZE_BITS) or (renderGenerations[pageIndex] ?: 0).toLong()

    /** Bumped when the pages themselves change (inserted, deleted, moved): every page reloads. */
    public var documentRevision: Int by mutableStateOf(0)
        private set

    /** The render generation of page [pageIndex]: changes whenever it must be drawn again. */
    public fun pageRevision(pageIndex: Int): Int =
        documentRevision * PAGE_REVISION_STRIDE + (pageRevisions[pageIndex] ?: 0)

    /** The content generation of page [pageIndex]: changes when its text, links or widgets may have. */
    internal fun pageContentRevision(pageIndex: Int): Int =
        documentRevision * PAGE_REVISION_STRIDE + (pageContentRevisions[pageIndex] ?: 0)

    /**
     * Opens [bytes] as a PDF, replacing the current document. Failures do not throw: they are
     * reported through [error] ([PdfError.PasswordRequired] when [password] is missing or wrong).
     */
    public suspend fun open(
        bytes: ByteArray,
        password: String? = null,
    ): Unit =
        openMutex.withLock {
            if (disposed) return@withLock
            isLoading = true
            error = null
            try {
                document?.close()
                document = null
                cacheMutex.withLock { clearRenders() }
                thumbCacheMutex.withLock { thumbCache.clear() }
                val doc = openPdfDocument(bytes, password)
                document = doc
                pageCount = doc.pageCount
                metadata = doc.metadata
                outline = runCatching { doc.outline() }.getOrDefault(emptyList())
                resetDocumentState()
            } catch (e: CancellationException) {
                throw e
            } catch (e: PdfPasswordException) {
                error = PdfError.PasswordRequired()
                pageCount = 0
                metadata = PdfMetadata()
                outline = emptyList()
                resetDocumentState()
            } catch (e: PdfFormatException) {
                error = PdfError.InvalidFormat()
                pageCount = 0
                metadata = PdfMetadata()
                outline = emptyList()
                resetDocumentState()
            } catch (t: Throwable) {
                error = PdfError.NativeFailure(t.message ?: "Unable to open PDF", t)
                pageCount = 0
                metadata = PdfMetadata()
                outline = emptyList()
                resetDocumentState()
            } finally {
                isLoading = false
            }
        }

    /** Page dimensions in points, or null if the document isn't open or the index is out of range. */
    public suspend fun pageSize(pageIndex: Int): PageSize? = document?.pageSize(pageIndex)

    /**
     * Page [pageIndex] at [widthPx] × [heightPx]: from the cache, or rendered once however many
     * ask for it at the same time (the page on screen and a prefetch of it share one render).
     * A render the page was invalidated during is not cached. Only FULL renders are cached.
     */
    internal suspend fun renderPage(
        pageIndex: Int,
        widthPx: Int,
        heightPx: Int,
        quality: RenderQuality = RenderQuality.FULL,
    ): ImageBitmap? {
        val doc = document ?: return null
        if (widthPx <= 0 || heightPx <= 0 || pageIndex !in 0 until pageCount) return null
        if (quality != RenderQuality.FULL) return doc.renderImageBitmap(pageIndex, widthPx, heightPx, quality)
        while (true) {
            var shared: CompletableDeferred<RenderOutcome>? = null
            var own: CompletableDeferred<RenderOutcome>? = null
            var generation = 0L
            val key = PdfRenderCache.Key(pageIndex, PdfRenderCache.quantize(widthPx))
            cacheMutex.withLock {
                cache.get(pageIndex, widthPx)?.let { return it }
                generation = renderGeneration(pageIndex)
                shared = rendersInFlight[key]
                if (shared == null) own = CompletableDeferred<RenderOutcome>().also { rendersInFlight[key] = it }
            }
            shared?.let { running ->
                when (val outcome = running.await()) {
                    is RenderOutcome.Done -> return outcome.bitmap
                    RenderOutcome.Abandoned -> return@let // its owner was cancelled: render here
                }
            } ?: run {
                val mine = checkNotNull(own)
                var outcome: RenderOutcome = RenderOutcome.Abandoned
                try {
                    val rendered = doc.renderImageBitmap(pageIndex, widthPx, heightPx, quality)
                    outcome = RenderOutcome.Done(rendered)
                    cacheMutex.withLock {
                        // Not cached when the page changed while it rendered: the next request draws it again.
                        if (rendered != null && renderGeneration(pageIndex) == generation) {
                            cache.put(pageIndex, widthPx, rendered)
                        }
                    }
                    return rendered
                } finally {
                    withContext(NonCancellable) {
                        cacheMutex.withLock { if (rendersInFlight[key] === mine) rendersInFlight.remove(key) }
                    }
                    mine.complete(outcome)
                }
            }
        }
    }

    /**
     * Something to show for page [pageIndex] until its render arrives, for free: a render of it
     * at another width, or its thumbnail. (A low-resolution render was drawn first before: on a
     * scanned page it cost 70 % of the full one, image decoding included, for 13 ms sooner.)
     */
    internal suspend fun placeholder(pageIndex: Int): ImageBitmap? =
        cacheMutex.withLock { cache.anyWidth(pageIndex) } ?: thumbCacheMutex.withLock { thumbCache.anyWidth(pageIndex) }

    /**
     * Render a page into the thumbnail cache (kept separate so sidebar scrolling doesn't
     * evict reader-page bitmaps). Always uses [RenderQuality.PREVIEW].
     */
    internal suspend fun renderThumbnail(
        pageIndex: Int,
        widthPx: Int,
        heightPx: Int,
    ): ImageBitmap? {
        val doc = document ?: return null
        if (widthPx <= 0 || heightPx <= 0 || pageIndex !in 0 until pageCount) return null
        thumbCacheMutex.withLock { thumbCache.get(pageIndex, widthPx) }?.let { return it }
        val rendered = doc.renderImageBitmap(pageIndex, widthPx, heightPx, RenderQuality.PREVIEW) ?: return null
        thumbCacheMutex.withLock { thumbCache.put(pageIndex, widthPx, rendered) }
        return rendered
    }

    /** Fire-and-forget: ensure a page is in cache at the given width. Best-effort, swallows errors. */
    public fun prefetch(
        pageIndex: Int,
        widthPx: Int,
        quality: RenderQuality = RenderQuality.FULL,
    ) {
        if (widthPx <= 0) return
        if (quality != RenderQuality.FULL) return // only FULL renders are cached
        scope.launch {
            val doc = document ?: return@launch
            if (pageIndex !in 0 until pageCount) return@launch
            cacheMutex.withLock { cache.get(pageIndex, widthPx) }?.let { return@launch }
            try {
                val ps = doc.pageSize(pageIndex)
                val heightPx = (widthPx / ps.aspectRatio).toInt().coerceAtLeast(1)
                renderPage(pageIndex, widthPx, heightPx, quality)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Prefetch is opportunistic — drop failures.
            }
        }
    }

    /** Plain text of page [pageIndex], empty when no document is open or the index is out of range. */
    public suspend fun pageText(pageIndex: Int): String {
        val doc = document ?: return ""
        if (pageIndex !in 0 until pageCount) return ""
        return doc.pageText(pageIndex)
    }

    /** Text geometry of page [pageIndex], or null when no document is open or the index is out of range. */
    public suspend fun pageTextLayout(pageIndex: Int): PageTextLayout? {
        val doc = document ?: return null
        if (pageIndex !in 0 until pageCount) return null
        return doc.pageTextLayout(pageIndex)
    }

    /** Clickable links of a page (annotations + text-detected URLs), or null if not open. */
    public suspend fun pageLinks(pageIndex: Int): PageLinks? {
        val doc = document ?: return null
        if (pageIndex !in 0 until pageCount) return null
        return doc.pageLinks(pageIndex)
    }

    // ------------------------------------------------------------ navigation and search

    /** Asks [PdfReader] to scroll to page [pageIndex]. */
    public fun goToPage(pageIndex: Int) {
        if (pageIndex in 0 until pageCount) requestedPage = pageIndex
    }

    /** Called by [PdfReader] once it scrolled to [requestedPage]. */
    public fun onPageRequestHandled() {
        requestedPage = -1
    }

    /**
     * Finds [query] in the whole document into [searchResults] and makes the first match the
     * current one (scrolled to). An empty [query] clears the results.
     */
    public suspend fun search(
        query: String,
        matchCase: Boolean = false,
        wholeWord: Boolean = false,
    ): List<PdfSearchMatch> {
        val doc = document
        val matches = if (doc == null || query.isEmpty()) emptyList() else doc.search(query, matchCase, wholeWord)
        searchResults = matches
        searchResultsByPage = matches.groupBy { it.pageIndex }
        currentSearchResult = if (matches.isEmpty()) -1 else 0
        matches.firstOrNull()?.let { goToPage(it.pageIndex) }
        return matches
    }

    /** Makes the next match (wrapping around) current and scrolls to it; null when there is none. */
    public fun nextSearchResult(): PdfSearchMatch? = moveSearch(1)

    /** Makes the previous match current and scrolls to it. */
    public fun previousSearchResult(): PdfSearchMatch? = moveSearch(-1)

    /** Clears [searchResults]. */
    public fun clearSearch() {
        searchResults = emptyList()
        searchResultsByPage = emptyMap()
        currentSearchResult = -1
    }

    private fun moveSearch(step: Int): PdfSearchMatch? {
        val results = searchResults
        if (results.isEmpty()) return null
        currentSearchResult = ((currentSearchResult + step) % results.size + results.size) % results.size
        return results[currentSearchResult].also { goToPage(it.pageIndex) }
    }

    // ------------------------------------------------------------ forms

    /**
     * Sends [event] to the form of page [pageIndex] (what [PdfPage] does when forms are
     * enabled), then redraws the pages PDFium invalidated.
     */
    public suspend fun formEvent(
        pageIndex: Int,
        event: PdfFormEvent,
    ): PdfFormEventResult? {
        val doc = document ?: return null
        val result = doc.formEvent(pageIndex, event)
        focusedFormField = if (result.focusedAnnotationIndex >= 0) pageIndex to result.focusedAnnotationIndex else null
        if (result.changed) isModified = true
        val dirty = result.invalidatedPages.toMutableSet()
        // A handled event can change the page's pixels without PDFium invalidating it (a check
        // box toggled on release, the caret): draw it again.
        if (result.changed || result.handled) dirty += pageIndex
        dirty.forEach { invalidatePage(it) }
        if (result.goToPage >= 0) goToPage(result.goToPage)
        return result
    }

    /** The form field widgets of page [pageIndex] (annotations with a [PdfAnnotation.formField]). */
    public suspend fun formWidgets(pageIndex: Int): List<PdfAnnotation> {
        val doc = document ?: return emptyList()
        if (pageIndex !in 0 until pageCount) return emptyList()
        return doc.annotations(pageIndex).filter { it.formField != null }
    }

    // ------------------------------------------------------------ editing

    /**
     * Runs [block] on the open document to change it (annotations, form values, pages), then
     * redraws: the pages in [pages], or every page when null (pages inserted, deleted, moved).
     * Null when no document is open.
     */
    public suspend fun <R> edit(
        pages: Collection<Int>? = null,
        block: suspend (PdfDocument) -> R,
    ): R? {
        val doc = document ?: return null
        val result = block(doc)
        isModified = true
        if (pages == null) {
            pageCount = doc.pageCount
            cacheMutex.withLock { clearRenders() }
            thumbCacheMutex.withLock { thumbCache.clear() }
            pageRevisions.clear()
            pageContentRevisions.clear()
            documentRevision++
            outline = runCatching { doc.outline() }.getOrDefault(outline)
        } else {
            pages.forEach {
                invalidatePage(it)
                pageContentRevisions[it] = (pageContentRevisions[it] ?: 0) + 1
            }
        }
        return result
    }

    /** Highlights [match] (see [PdfDocument.markText]); its annotation index, or -1. */
    public suspend fun markText(
        match: PdfSearchMatch,
        type: PdfAnnotationType = PdfAnnotationType.HIGHLIGHT,
        color: PdfColor = PdfColor.HIGHLIGHT,
    ): Int = edit(listOf(match.pageIndex)) { it.markText(match, type, color) } ?: -1

    /** The document as a PDF file, with its edits and form values; null when none is open. */
    public suspend fun save(options: PdfSaveOptions = PdfSaveOptions()): ByteArray? {
        val bytes = document?.save(options) ?: return null
        if (!options.incremental) isModified = false
        return bytes
    }

    /** Drops the renders of page [pageIndex] so it is drawn again. */
    public suspend fun invalidatePage(pageIndex: Int) {
        cacheMutex.withLock {
            cache.removePage(pageIndex)
            renderGenerations[pageIndex] = (renderGenerations[pageIndex] ?: 0) + 1
            rendersInFlight.keys.removeAll { it.pageIndex == pageIndex }
        }
        thumbCacheMutex.withLock { thumbCache.removePage(pageIndex) }
        pageRevisions[pageIndex] = (pageRevisions[pageIndex] ?: 0) + 1
    }

    /** Empties the render cache; renders still running are not cached (under [cacheMutex]). */
    private fun clearRenders() {
        cache.clear()
        rendersInFlight.clear()
        renderEpoch++
    }

    private fun resetDocumentState() {
        searchResults = emptyList()
        searchResultsByPage = emptyMap()
        currentSearchResult = -1
        requestedPage = -1
        focusedFormField = null
        isModified = false
        pageRevisions.clear()
        pageContentRevisions.clear()
        documentRevision++
    }

    /** Closes the document and frees the caches. The state cannot be used afterwards. */
    public fun dispose() {
        scope
            .launch {
                openMutex.withLock {
                    disposed = true
                    document?.close()
                    document = null
                    cacheMutex.withLock { clearRenders() }
                    thumbCacheMutex.withLock { thumbCache.clear() }
                }
            }.invokeOnCompletion { scope.cancel() }
    }

    internal fun launchOnScope(block: suspend CoroutineScope.() -> Unit): Job = scope.launch(block = block)

    /** Default cache budgets. */
    public companion object {
        /**
         * 64 MB default budget for full-quality reader renders. At 2048 px max width this fits
         * 3-4 pages — enough for the visible page + ±2 prefetch on a desktop viewport.
         * Native pixels live outside the JVM heap, so oversizing this directly inflates the
         * process RSS (Skia Cleaner only runs on GC pressure, which a tiny heap doesn't trigger).
         */
        public const val DEFAULT_CACHE_BYTES: Long = 64L * 1024 * 1024

        /**
         * 12 MB for sidebar/strip thumbnails. At 240 px wide each thumbnail is ~280 KB, so this
         * caches ~40 thumbs — plenty to cover a visible strip plus scroll momentum.
         */
        public const val DEFAULT_THUMBNAIL_CACHE_BYTES: Long = 12L * 1024 * 1024

        private const val PAGE_REVISION_STRIDE = 1 shl 20
    }
}

/** How a shared render ended: its bitmap (null when the page cannot be drawn), or abandoned by a cancelled owner. */
private sealed interface RenderOutcome {
    class Done(
        val bitmap: ImageBitmap?,
    ) : RenderOutcome

    data object Abandoned : RenderOutcome
}

/**
 * Remembers a [PdfReaderState] with the given render cache budgets, disposed when it leaves
 * the composition.
 */
@Composable
public fun rememberPdfReaderState(
    cacheBytes: Long = PdfReaderState.DEFAULT_CACHE_BYTES,
    thumbnailCacheBytes: Long = PdfReaderState.DEFAULT_THUMBNAIL_CACHE_BYTES,
): PdfReaderState {
    val state =
        remember(cacheBytes, thumbnailCacheBytes) {
            PdfReaderState(cacheBytes, thumbnailCacheBytes)
        }
    DisposableEffect(state) {
        onDispose { state.dispose() }
    }
    return state
}
