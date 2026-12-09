package dev.nucleusframework.launcher.windows

import dev.nucleusframework.graalvm.annotations.NativeImageAccess

/**
 * Callback for thumbnail toolbar button clicks.
 *
 * Called on the AWT Event Dispatch Thread when a thumbnail toolbar button is clicked.
 * The native WndProc invokes [onThumbButtonClick] via JNI.
 */
public fun interface ThumbBarClickListener {
    /** Called when the thumbnail toolbar button identified by [buttonId] is clicked. */
    @NativeImageAccess(jni = true)
    public fun onThumbButtonClick(buttonId: Int)
}
