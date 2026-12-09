package dev.nucleusframework.youtube

import androidx.compose.runtime.Immutable

/**
 * How a [YouTubePlayerSurface] sets up its player. Read when the surface's page is built: a
 * change reloads the page (the video resumes where it was).
 *
 * @property origin The `https://` origin the player page is served under. YouTube requires an
 * embedding app to identify itself by the Referer of its player, whose domain must be the app's
 * identifier (error 153 otherwise). Null (the default) uses `https://<application id>`: the
 * plugin's `packageName` on the desktop, the package name on Android, the bundle id on iOS.
 * @property privacyEnhanced Whether the player comes from `youtube-nocookie.com`, YouTube's
 * privacy-enhanced mode (no cookies until the video plays).
 * @property interfaceLanguage The player's interface language (ISO 639-1, `hl`), the user's by default.
 * @property captionsLanguage Captions shown by default (ISO 639-1, `cc_lang_pref`), none by default.
 */
@Immutable
public class YouTubePlayerOptions(
    public val origin: String? = null,
    public val privacyEnhanced: Boolean = true,
    public val interfaceLanguage: String? = null,
    public val captionsLanguage: String? = null,
) {
    override fun equals(other: Any?): Boolean =
        other is YouTubePlayerOptions &&
            origin == other.origin &&
            privacyEnhanced == other.privacyEnhanced &&
            interfaceLanguage == other.interfaceLanguage &&
            captionsLanguage == other.captionsLanguage

    override fun hashCode(): Int {
        var result = origin.hashCode()
        result = 31 * result + privacyEnhanced.hashCode()
        result = 31 * result + interfaceLanguage.hashCode()
        result = 31 * result + captionsLanguage.hashCode()
        return result
    }

    override fun toString(): String =
        "YouTubePlayerOptions(origin=$origin, privacyEnhanced=$privacyEnhanced, " +
            "interfaceLanguage=$interfaceLanguage, captionsLanguage=$captionsLanguage)"
}
