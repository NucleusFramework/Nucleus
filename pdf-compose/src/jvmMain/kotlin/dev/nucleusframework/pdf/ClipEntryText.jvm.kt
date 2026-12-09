package dev.nucleusframework.pdf

import androidx.compose.ui.platform.ClipEntry
import java.awt.datatransfer.StringSelection

// java.awt.datatransfer is plain data: it starts no AWT toolkit (Tao's clipboards accept it).
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal actual fun textClipEntry(text: String): ClipEntry = ClipEntry(StringSelection(text))
