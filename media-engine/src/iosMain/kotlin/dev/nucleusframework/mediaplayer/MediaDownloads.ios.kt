package dev.nucleusframework.mediaplayer

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** iOS: not written yet (AVAssetDownloadURLSession would store HLS): every download fails. */
public actual object MediaDownloads {
    private val state = MutableStateFlow<List<MediaDownload>>(emptyList())
    public actual val downloads: StateFlow<List<MediaDownload>> get() = state

    public actual fun download(
        uri: String,
        headers: Map<String, String>,
    ) {
        state.value = state.value.filter { it.uri != uri } +
            MediaDownload(uri, DownloadState.FAILED, error = "offline downloads are not available on iOS yet")
    }

    public actual fun remove(uri: String) {
        state.value = state.value.filter { it.uri != uri }
    }
}
