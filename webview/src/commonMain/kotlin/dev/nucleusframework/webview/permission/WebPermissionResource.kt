package dev.nucleusframework.webview.permission

/**
 * A protected resource a web page can request access to through a [WebPermissionRequest].
 */
public enum class WebPermissionResource {
    /** Camera / video capture (for example `navigator.mediaDevices.getUserMedia({ video: true })`). */
    Camera,

    /** Microphone / audio capture (for example `navigator.mediaDevices.getUserMedia({ audio: true })`). */
    Microphone,

    /** Screen or window capture (for example `navigator.mediaDevices.getDisplayMedia(...)`). */
    DisplayCapture,
}
