package dev.nucleusframework.mediaplayer

import kotlinx.coroutines.flow.StateFlow

/** Where a [MediaDownload] stands. */
public enum class DownloadState {
    /** Waiting for its turn. */
    QUEUED,

    /** Being fetched. */
    DOWNLOADING,

    /** Stored whole: opening its URI plays it from the device, network or not. */
    COMPLETED,

    /** Stopped on an error ([MediaDownload.error]); [MediaDownloads.download] tries again. */
    FAILED,
}

/**
 * One media kept for offline playback, identified by the URI it was downloaded from.
 *
 * @property uri the URI downloaded, the one a player opens to play it.
 * @property state where the download stands.
 * @property bytesDownloaded bytes stored so far.
 * @property totalBytes the size to store, -1 while unknown (a stream's until it completes).
 * @property error why it failed, null otherwise.
 */
public data class MediaDownload(
    val uri: String,
    val state: DownloadState,
    val bytesDownloaded: Long = 0,
    val totalBytes: Long = -1,
    val error: String? = null,
)

/**
 * Offline playback: [download] stores a media (a file, or an HLS stream with every variant,
 * rendition and segment it references) on the device, and from then on a player opening the same
 * URI plays the stored copy, network or not, until [remove]. Downloads survive the app's restart.
 *
 * Android: Media3's `DownloadManager` (DASH and Smooth Streaming too, with their modules), read
 * through its own cache. Desktop: a downloader of ours into the app's data directory
 * (`nucleus.media.downloadsDir` overrides it), served to the engine from the disk. Web: Cache
 * Storage, played from object URLs. iOS: the same downloader into Application Support, a stored
 * stream served on loopback.
 */
public expect object MediaDownloads {
    /** Every download, in progress or stored, with its progress. */
    public val downloads: StateFlow<List<MediaDownload>>

    /**
     * Starts downloading [uri] with [headers] on its requests; returns at once. Does nothing when
     * it is already stored or in progress; a failed download starts over.
     */
    public fun download(
        uri: String,
        headers: Map<String, String> = emptyMap(),
    )

    /** Stops [uri]'s download if it runs, and deletes what was stored. */
    public fun remove(uri: String)
}

/** The download of [uri], or null. */
internal fun MediaDownloads.downloadOf(uri: String): MediaDownload? = downloads.value.firstOrNull { it.uri == uri }

/** Whether [uri] is stored whole. */
internal fun MediaDownloads.isStored(uri: String): Boolean = downloadOf(uri)?.state == DownloadState.COMPLETED
