package dev.nucleusframework.notification.common

import dev.nucleusframework.notification.InterruptionLevel
import dev.nucleusframework.notification.NotificationSound
import dev.nucleusframework.notification.linux.Urgency
import dev.nucleusframework.notification.windows.ToastAudioSource
import dev.nucleusframework.notification.windows.ToastDuration
import dev.nucleusframework.notification.windows.ToastScenario
import dev.nucleusframework.notification.linux.NotificationSound as LinuxNotificationSound

/**
 * Linux-specific notification options, configured via the `linux { }` block of the
 * [notification] DSL. These are applied only when the notification is delivered on Linux;
 * on any other platform the block is ignored.
 *
 * The cross-platform [notification] fields (title, message, image, buttons, callbacks) are
 * always used as the base — these options only add Linux-specific behavior on top.
 *
 * @property urgency freedesktop urgency hint. `CRITICAL` is shown prominently and, on most
 *   servers, breaks through Do Not Disturb and never auto-expires.
 * @property category Notification type category, e.g. `"email.arrived"` or `"im.received"`.
 * @property transient If `true`, the notification bypasses the notification log/history.
 * @property resident If `true`, the notification is not removed when one of its actions is invoked.
 * @property expireTimeout Auto-dismiss timeout in milliseconds: `null`/`-1` = server default,
 *   `0` = never expires, positive = auto-close after that many milliseconds.
 * @property sound Sound from the freedesktop sound theme (`sound-name` hint), e.g.
 *   `NotificationSound.Notification.MESSAGE_NEW_INSTANT`, or `NotificationSound.Custom` for a
 *   name outside the specification. `null` (the default) sends no hint: the server decides, and
 *   most play nothing then (GNOME Shell, dunst, mako). Servers that do not play sounds ignore
 *   it, and it is dropped inside a Flatpak (the notification portal is used there). To play
 *   none, set [NotificationBuilder.silent] instead.
 * @property soundFile Absolute path of a sound file to play (`sound-file` hint), honored by the
 *   same servers as [sound]; when both are set, the server picks.
 */
@NotificationDsl
public class LinuxNotificationScope internal constructor() {
    public var urgency: Urgency? = null
    public var category: String? = null
    public var transient: Boolean? = null
    public var resident: Boolean? = null
    public var expireTimeout: Int? = null
    public var sound: LinuxNotificationSound? = null
    public var soundFile: String? = null
}

/**
 * macOS-specific notification options, configured via the `macos { }` block of the
 * [notification] DSL. Applied only when the notification is delivered on macOS.
 *
 * @property interruptionLevel `UNNotificationInterruptionLevel` (macOS 12+). `TIME_SENSITIVE`
 *   and `CRITICAL` require the corresponding Apple entitlement; without it the system falls
 *   back to `ACTIVE`.
 * @property relevanceScore Score in `0.0..1.0` used to sort the app's notifications in a group.
 * @property subtitle Subtitle shown between the title and the body.
 * @property sound Sound played with the notification. `null` (the default) plays the system's
 *   default notification sound. Use `NotificationSound.Named(SystemSound.GLASS)` for one of the
 *   built-in macOS alert sounds, `NotificationSound.Named("chime.caf")` for a sound in the app
 *   bundle or `Library/Sounds`, and the critical variants for a critical alert (they need
 *   Apple's critical-alerts entitlement). To play none, set [NotificationBuilder.silent]
 *   instead. Requires the `SOUND` authorization.
 */
@NotificationDsl
public class MacNotificationScope internal constructor() {
    public var interruptionLevel: InterruptionLevel? = null
    public var relevanceScore: Double? = null
    public var subtitle: String? = null
    public var sound: NotificationSound? = null
}

/**
 * Windows-specific notification options, configured via the `windows { }` block of the
 * [notification] DSL. Applied only when the notification is delivered on Windows.
 *
 * @property scenario Toast scenario. `URGENT` (Windows 11+) breaks through Focus Assist;
 *   `REMINDER`/`ALARM` keep the toast on screen until dismissed.
 * @property duration How long the toast stays on screen before moving to the Action Center.
 * @property sound Built-in Windows sound (`ToastAudioSource`). `null` (the default) plays the
 *   default notification sound. The `ALARM*` / `CALL*` sounds are the looping sounds, meant for
 *   [loopSound].
 * @property customSound URI of another sound, used instead of [sound]: an `ms-appx:///` file
 *   in the app package or an `ms-resource:` resource (`.aac`, `.flac`, `.m4a`, `.mp3`, `.wav`,
 *   `.wma`; Windows 10 1511+), or an `ms-winsoundevent:` URI. `ms-appdata:`, `http(s)://` and
 *   file-system paths are not supported, and Microsoft does not document custom sounds for
 *   unpackaged apps.
 * @property loopSound If `true`, the sound repeats while the toast is on screen. Windows requires
 *   the toast's [duration] to be set with a looping sound; when it is unset, the notification is
 *   sent with `ToastDuration.LONG`.
 *
 * To play no sound, set [NotificationBuilder.silent] instead.
 */
@NotificationDsl
public class WindowsNotificationScope internal constructor() {
    public var scenario: ToastScenario? = null
    public var duration: ToastDuration? = null
    public var sound: ToastAudioSource? = null
    public var customSound: String? = null
    public var loopSound: Boolean? = null
}
