package dev.nucleusframework.notification.common.internal

import dev.nucleusframework.notification.NotificationSound
import dev.nucleusframework.notification.SystemSound
import dev.nucleusframework.notification.common.notification
import dev.nucleusframework.notification.windows.ToastAudio
import dev.nucleusframework.notification.windows.ToastAudioSource
import dev.nucleusframework.notification.windows.ToastDuration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import dev.nucleusframework.notification.linux.NotificationSound as LinuxNotificationSound

class NotificationSoundsTest {
    // ── macOS ───────────────────────────────────────────────────────

    @Test
    fun `macos plays the default sound when nothing is set`() {
        assertEquals(NotificationSound.Default, macSoundFor(notification(title = "x")))
        assertEquals(NotificationSound.Default, macSoundFor(notification(title = "x") { macos {} }))
    }

    @Test
    fun `macos plays the sound the block picked`() {
        val n = notification(title = "x") { macos { sound = NotificationSound.Named(SystemSound.SUBMARINE) } }
        assertEquals(NotificationSound.Named("Submarine.aiff"), macSoundFor(n))
    }

    @Test
    fun `macos silent wins over a picked sound`() {
        val n =
            notification(title = "x") {
                silent = true
                macos { sound = NotificationSound.Named("chime.caf") }
            }
        assertNull(macSoundFor(n))
    }

    @Test
    fun `system sounds name the files shipped in System Library Sounds`() {
        SystemSound.entries.forEach { sound ->
            assertEquals(sound.name.lowercase() + ".aiff", sound.fileName.lowercase())
        }
        assertEquals(
            NotificationSound.CriticalNamed("Basso.aiff", 0.5f),
            NotificationSound.CriticalNamed(SystemSound.BASSO, 0.5f),
        )
    }

    // ── Windows ─────────────────────────────────────────────────────

    @Test
    fun `windows keeps the default sound when nothing is set`() {
        assertNull(windowsAudioFor(notification(title = "x")))
        assertNull(windowsAudioFor(notification(title = "x") { windows {} }))
    }

    @Test
    fun `windows maps the block sound options to toast audio`() {
        val n =
            notification(title = "x") {
                windows {
                    sound = ToastAudioSource.CALL3
                    loopSound = true
                }
            }
        assertEquals(ToastAudio(source = ToastAudioSource.CALL3, loop = true), windowsAudioFor(n))

        val custom = notification(title = "x") { windows { customSound = "ms-appx:///Assets/chime.wav" } }
        assertEquals(ToastAudio(customSource = "ms-appx:///Assets/chime.wav"), windowsAudioFor(custom))
    }

    @Test
    fun `windows silent wins over a picked sound`() {
        val n =
            notification(title = "x") {
                silent = true
                windows { sound = ToastAudioSource.MAIL }
            }
        assertEquals(ToastAudio(silent = true), windowsAudioFor(n))
    }

    @Test
    fun `windows sends a long toast for a looping sound without a duration`() {
        val loop = notification(title = "x") { windows { loopSound = true } }
        assertEquals(ToastDuration.LONG, windowsDurationFor(loop))

        val short =
            notification(title = "x") {
                windows {
                    loopSound = true
                    duration = ToastDuration.SHORT
                }
            }
        assertEquals(ToastDuration.SHORT, windowsDurationFor(short))

        assertNull(windowsDurationFor(notification(title = "x")))
        assertNull(windowsDurationFor(notification(title = "x") { windows { sound = ToastAudioSource.MAIL } }))
        assertNull(
            windowsDurationFor(
                notification(title = "x") {
                    silent = true
                    windows { loopSound = true }
                },
            ),
        )
    }

    // ── Linux ───────────────────────────────────────────────────────

    @Test
    fun `linux leaves the server default when nothing is set`() {
        assertEquals(LinuxSoundHints(null, null, null), linuxSoundHintsFor(notification(title = "x")))
    }

    @Test
    fun `linux maps the block sound name and file to hints`() {
        val n =
            notification(title = "x") {
                linux {
                    sound = LinuxNotificationSound.Notification.COMPLETE_DOWNLOAD
                    soundFile = "/tmp/chime.oga"
                }
            }
        assertEquals(
            LinuxSoundHints(LinuxNotificationSound.Notification.COMPLETE_DOWNLOAD, "/tmp/chime.oga", null),
            linuxSoundHintsFor(n),
        )
    }

    @Test
    fun `linux silent suppresses the sound and drops the picked one`() {
        val n =
            notification(title = "x") {
                silent = true
                linux { sound = LinuxNotificationSound.Custom("x-app-ping") }
            }
        assertEquals(LinuxSoundHints(null, null, true), linuxSoundHintsFor(n))
    }
}
