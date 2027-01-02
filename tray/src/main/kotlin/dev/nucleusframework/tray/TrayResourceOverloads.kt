@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package dev.nucleusframework.tray

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.core.runtime.Platform.Windows
import dev.nucleusframework.tray.menu.ComposableTrayMenuScope
import dev.nucleusframework.tray.menu.TrayMenuBuilder
import dev.nucleusframework.tray.utils.IconRenderProperties
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import kotlin.internal.LowPriorityInOverloadResolution

/** As [Tray], reporting this icon's registration to [state] when supplied. */
@Composable
@LowPriorityInOverloadResolution
public fun Tray(
    state: TrayState?,
    windowsIcon: Painter,
    macLinuxIcon: ImageVector,
    tint: Color? = null,
    iconRenderProperties: IconRenderProperties = IconRenderProperties.forCurrentOperatingSystem(),
    tooltip: String,
    primaryAction: (() -> Unit)? = null,
    onMenuOpened: (() -> Unit)? = null,
    menuContent: (TrayMenuBuilder.() -> Unit)? = null,
) {
    val os = Platform.Current

    if (os == Windows) {
        // Use Painter for Windows
        Tray(
            state = state,
            icon = windowsIcon,
            iconRenderProperties = iconRenderProperties,
            tooltip = tooltip,
            primaryAction = primaryAction,
            onMenuOpened = onMenuOpened,
            menuContent = menuContent,
        )
    } else {
        // Use ImageVector for macOS and Linux
        Tray(
            state = state,
            icon = macLinuxIcon,
            tint = tint,
            iconRenderProperties = iconRenderProperties,
            tooltip = tooltip,
            primaryAction = primaryAction,
            onMenuOpened = onMenuOpened,
            menuContent = menuContent,
        )
    }
}

/** As [Tray], reporting this icon's registration to [state] when supplied. */
@Composable
@LowPriorityInOverloadResolution
public fun Tray(
    state: TrayState?,
    icon: DrawableResource,
    iconRenderProperties: IconRenderProperties = IconRenderProperties.forCurrentOperatingSystem(),
    tooltip: String,
    primaryAction: (() -> Unit)? = null,
    onMenuOpened: (() -> Unit)? = null,
    menuContent: (TrayMenuBuilder.() -> Unit)? = null,
) {
    // Convert DrawableResource to Painter and delegate to the Painter overload
    val painter = painterResource(icon)
    Tray(
        state = state,
        icon = painter,
        iconRenderProperties = iconRenderProperties,
        tooltip = tooltip,
        primaryAction = primaryAction,
        onMenuOpened = onMenuOpened,
        menuContent = menuContent,
    )
}

/** As [Tray], reporting this icon's registration to [state] when supplied. */
@Composable
@LowPriorityInOverloadResolution
public fun Tray(
    state: TrayState?,
    windowsIcon: DrawableResource,
    macLinuxIcon: ImageVector,
    tint: Color? = null,
    iconRenderProperties: IconRenderProperties = IconRenderProperties.forCurrentOperatingSystem(),
    tooltip: String,
    primaryAction: (() -> Unit)? = null,
    onMenuOpened: (() -> Unit)? = null,
    menuContent: (TrayMenuBuilder.() -> Unit)? = null,
) {
    val os = Platform.Current

    if (os == Windows) {
        // Convert DrawableResource to Painter for Windows and delegate
        val painter = painterResource(windowsIcon)
        Tray(
            state = state,
            icon = painter,
            iconRenderProperties = iconRenderProperties,
            tooltip = tooltip,
            primaryAction = primaryAction,
            onMenuOpened = onMenuOpened,
            menuContent = menuContent,
        )
    } else {
        // Use ImageVector for macOS and Linux
        Tray(
            state = state,
            icon = macLinuxIcon,
            tint = tint,
            iconRenderProperties = iconRenderProperties,
            tooltip = tooltip,
            primaryAction = primaryAction,
            onMenuOpened = onMenuOpened,
            menuContent = menuContent,
        )
    }
}

/** As [Tray], reporting this icon's registration to [state] when supplied. */
@Composable
public fun Tray(
    state: TrayState?,
    icon: DrawableResource,
    iconRenderProperties: IconRenderProperties = IconRenderProperties.forCurrentOperatingSystem(),
    tooltip: String,
    primaryAction: (() -> Unit)? = null,
    onMenuOpened: (() -> Unit)? = null,
    menuContent: (@Composable ComposableTrayMenuScope.() -> Unit)?,
) {
    val painter = painterResource(icon)
    val recorded = rememberRecordedMenuContent(menuContent)
    Tray(
        state = state,
        icon = painter,
        iconRenderProperties = iconRenderProperties,
        tooltip = tooltip,
        primaryAction = primaryAction,
        onMenuOpened = onMenuOpened,
        menuContent = recorded,
    )
}

/** As [Tray], reporting this icon's registration to [state] when supplied. */
@Composable
public fun Tray(
    state: TrayState?,
    windowsIcon: Painter,
    macLinuxIcon: ImageVector,
    tint: Color? = null,
    iconRenderProperties: IconRenderProperties = IconRenderProperties.forCurrentOperatingSystem(),
    tooltip: String,
    primaryAction: (() -> Unit)? = null,
    onMenuOpened: (() -> Unit)? = null,
    menuContent: (@Composable ComposableTrayMenuScope.() -> Unit)?,
) {
    val recorded = rememberRecordedMenuContent(menuContent)
    Tray(
        state = state,
        windowsIcon = windowsIcon,
        macLinuxIcon = macLinuxIcon,
        tint = tint,
        iconRenderProperties = iconRenderProperties,
        tooltip = tooltip,
        primaryAction = primaryAction,
        onMenuOpened = onMenuOpened,
        menuContent = recorded,
    )
}

/** As [Tray], reporting this icon's registration to [state] when supplied. */
@Composable
public fun Tray(
    state: TrayState?,
    windowsIcon: DrawableResource,
    macLinuxIcon: ImageVector,
    tint: Color? = null,
    iconRenderProperties: IconRenderProperties = IconRenderProperties.forCurrentOperatingSystem(),
    tooltip: String,
    primaryAction: (() -> Unit)? = null,
    onMenuOpened: (() -> Unit)? = null,
    menuContent: (@Composable ComposableTrayMenuScope.() -> Unit)?,
) {
    val recorded = rememberRecordedMenuContent(menuContent)
    Tray(
        state = state,
        windowsIcon = windowsIcon,
        macLinuxIcon = macLinuxIcon,
        tint = tint,
        iconRenderProperties = iconRenderProperties,
        tooltip = tooltip,
        primaryAction = primaryAction,
        onMenuOpened = onMenuOpened,
        menuContent = recorded,
    )
}
