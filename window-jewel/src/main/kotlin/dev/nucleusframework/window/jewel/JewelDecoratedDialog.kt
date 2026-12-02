package dev.nucleusframework.window.jewel

import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.window.DialogState
import androidx.compose.ui.window.rememberDialogState
import dev.nucleusframework.application.NucleusApplicationScope
import dev.nucleusframework.application.NucleusDecoratedDialogScope
import dev.nucleusframework.window.NucleusDecoratedWindowTheme
import org.jetbrains.jewel.foundation.theme.JewelTheme
import dev.nucleusframework.application.DecoratedDialog as NucleusDecoratedDialogFn
import dev.nucleusframework.window.tao.v2.DialogState as NucleusDialogState

/** Jewel-styled dialog. Use inside `nucleusApplication { … }`. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
public fun NucleusApplicationScope.JewelDecoratedDialog(
    onCloseRequest: () -> Unit,
    state: DialogState = rememberDialogState(),
    visible: Boolean = true,
    title: String = "",
    icon: Painter? = null,
    resizable: Boolean = false,
    enabled: Boolean = true,
    focusable: Boolean = true,
    onPreviewKeyEvent: (KeyEvent) -> Boolean = { false },
    onKeyEvent: (KeyEvent) -> Boolean = { false },
    content: @Composable NucleusDecoratedDialogScope.() -> Unit,
) {
    val windowStyle = rememberJewelWindowStyle()
    val titleBarStyle = rememberJewelTitleBarStyle()

    NucleusDecoratedWindowTheme(
        isDark = JewelTheme.isDark,
        windowStyle = windowStyle,
        titleBarStyle = titleBarStyle,
    ) {
        NucleusDecoratedDialogFn(
            onCloseRequest = onCloseRequest,
            state = state,
            visible = visible,
            title = title,
            icon = icon,
            resizable = resizable,
            enabled = enabled,
            focusable = focusable,
            onPreviewKeyEvent = onPreviewKeyEvent,
            onKeyEvent = onKeyEvent,
        ) {
            ProvideJewelSpellcheckMenu { content() }
        }
    }
}

/**
 * [JewelDecoratedDialog] overload for the AWT-free dialog API v2 clone
 * ([dev.nucleusframework.window.tao.v2.DialogState]).
 *
 * [state] has no default so `JewelDecoratedDialog(onCloseRequest) { }` still
 * resolves to the v1 overload.
 */
@ExperimentalComposeUiApi
@Suppress("FunctionNaming", "LongParameterList")
@Composable
public fun NucleusApplicationScope.JewelDecoratedDialog(
    onCloseRequest: () -> Unit,
    state: NucleusDialogState,
    visible: Boolean = true,
    title: String = "",
    icon: Painter? = null,
    resizable: Boolean = false,
    enabled: Boolean = true,
    focusable: Boolean = true,
    minSize: DpSize = DpSize.Unspecified,
    maxSize: DpSize = DpSize.Unspecified,
    onPreviewKeyEvent: (KeyEvent) -> Boolean = { false },
    onKeyEvent: (KeyEvent) -> Boolean = { false },
    content: @Composable NucleusDecoratedDialogScope.() -> Unit,
) {
    val windowStyle = rememberJewelWindowStyle()
    val titleBarStyle = rememberJewelTitleBarStyle()

    NucleusDecoratedWindowTheme(
        isDark = JewelTheme.isDark,
        windowStyle = windowStyle,
        titleBarStyle = titleBarStyle,
    ) {
        NucleusDecoratedDialogFn(
            onCloseRequest = onCloseRequest,
            state = state,
            visible = visible,
            title = title,
            icon = icon,
            resizable = resizable,
            enabled = enabled,
            focusable = focusable,
            minSize = minSize,
            maxSize = maxSize,
            onPreviewKeyEvent = onPreviewKeyEvent,
            onKeyEvent = onKeyEvent,
        ) {
            ProvideJewelSpellcheckMenu { content() }
        }
    }
}
