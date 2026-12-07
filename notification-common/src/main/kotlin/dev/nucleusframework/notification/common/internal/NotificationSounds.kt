package dev.nucleusframework.notification.common.internal

import dev.nucleusframework.notification.NotificationSound
import dev.nucleusframework.notification.common.Notification
import dev.nucleusframework.notification.windows.ToastAudio
import dev.nucleusframework.notification.windows.ToastDuration
import dev.nucleusframework.notification.linux.NotificationSound as LinuxNotificationSound

// How each platform dispatcher turns the common `silent` flag and its own block's sound options
// into the backend's sound. Kept free of native calls so the mapping is testable on any host.

/**
 * The `UNNotificationSound` of a common [Notification] on macOS: none if silent, else the
 * `macos { sound }` choice, else the system default, as Windows and Linux play theirs (#1051).
 */
internal fun macSoundFor(notification: Notification): NotificationSound? =
    if (notification.silent) null else notification.macos?.sound ?: NotificationSound.Default

/**
 * The toast `<audio>` element of a common [Notification] on Windows: silent if asked, the
 * `windows { }` sound options if any is set, else `null` (no element: the default sound).
 */
internal fun windowsAudioFor(notification: Notification): ToastAudio? {
    if (notification.silent) return ToastAudio(silent = true)
    val opts = notification.windows ?: return null
    if (opts.sound == null && opts.customSound == null && opts.loopSound == null) return null
    return ToastAudio(
        source = opts.sound,
        customSource = opts.customSound,
        loop = opts.loopSound ?: false,
    )
}

/**
 * The toast duration of a common [Notification] on Windows: the `windows { duration }` choice,
 * else `LONG` for a looping sound, since the toast schema requires a duration with `loop="true"`.
 */
internal fun windowsDurationFor(notification: Notification): ToastDuration? {
    val opts = notification.windows ?: return null
    return opts.duration ?: ToastDuration.LONG.takeIf { opts.loopSound == true && !notification.silent }
}

/** The sound hints of a common [Notification] on Linux. */
internal data class LinuxSoundHints(
    val soundName: LinuxNotificationSound?,
    val soundFile: String?,
    val suppressSound: Boolean?,
)

/**
 * The freedesktop sound hints of a common [Notification]: `suppress-sound` alone if silent, else
 * the `linux { }` sound name and file (unset hints leave the server's default sound).
 */
internal fun linuxSoundHintsFor(notification: Notification): LinuxSoundHints =
    if (notification.silent) {
        LinuxSoundHints(soundName = null, soundFile = null, suppressSound = true)
    } else {
        LinuxSoundHints(
            soundName = notification.linux?.sound,
            soundFile = notification.linux?.soundFile,
            suppressSound = null,
        )
    }
