package dev.nucleusframework.pdf

import androidx.compose.ui.platform.ClipEntry

internal actual fun textClipEntry(text: String): ClipEntry = ClipEntry.withPlainText(text)
