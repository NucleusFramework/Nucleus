package dev.nucleusframework.youtube

private val idPattern = Regex("[A-Za-z0-9_-]{11}")

private val urlPattern =
    Regex(
        """^(?:https?://)?(?:[\w-]+\.)?(?:youtube\.com|youtube-nocookie\.com|youtu\.be)/""" +
            """(?:watch\?(?:[^#]*&)?v=|embed/|shorts/|live/|v/|e/)?([A-Za-z0-9_-]{11})(?:[?&#/].*)?$""",
        RegexOption.IGNORE_CASE,
    )

/**
 * The video id in [urlOrId]: a bare 11-character id, or a YouTube URL (`watch?v=`, `youtu.be/`,
 * `embed/`, `shorts/`, `live/`, `youtube-nocookie.com`). Null when there is none.
 */
public fun youTubeVideoId(urlOrId: String): String? {
    val text = urlOrId.trim()
    if (idPattern.matches(text)) return text
    return urlPattern.find(text)?.groupValues?.get(1)
}
