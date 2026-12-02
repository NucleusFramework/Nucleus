package dev.nucleusframework.player.designsystem

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nucleusframework.player.core.menu.MenuAction
import org.jetbrains.jewel.ui.Orientation
import org.jetbrains.jewel.ui.component.DefaultButton
import org.jetbrains.jewel.ui.component.ListComboBox
import org.jetbrains.jewel.ui.component.MenuScope
import org.jetbrains.jewel.ui.component.OutlinedButton
import org.jetbrains.jewel.ui.component.Slider
import org.jetbrains.jewel.ui.component.separator
import org.jetbrains.jewel.ui.component.CheckboxRow as JewelCheckboxRow
import org.jetbrains.jewel.ui.component.Divider as JewelDivider
import org.jetbrains.jewel.ui.component.Icon as JewelIcon
import org.jetbrains.jewel.ui.component.PopupMenu as JewelPopupMenu
import org.jetbrains.jewel.ui.component.Text as JewelText
import org.jetbrains.jewel.ui.component.TextField as JewelTextField
import org.jetbrains.jewel.ui.component.Tooltip as JewelTooltip

object PlayerDimens {
    val gap = 8.dp
    val page = 12.dp
    val iconButton = 30.dp
}

val PlayerShape = RoundedCornerShape(4.dp)

@Composable
fun Text(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    style: androidx.compose.ui.text.TextStyle = PlayerTheme.typography.body,
    maxLines: Int = Int.MAX_VALUE,
) {
    JewelText(text, modifier, color = color, style = style, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

@Composable
fun Icon(
    icon: PlayerIcon,
    contentDescription: String?,
    modifier: Modifier = Modifier,
) {
    JewelIcon(icon.key, contentDescription, modifier)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Tooltip(
    text: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    JewelTooltip(tooltip = { JewelText(text) }, modifier = modifier, content = content)
}

/**
 * IntelliJ toolbar-style icon button: hover and active backgrounds, a tooltip. [clickModifier]
 * replaces the plain click (a title bar passes its own, see [TitleBarMenus]).
 */
@Composable
fun IconAction(
    icon: PlayerIcon,
    description: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    active: Boolean = false,
    size: Dp = PlayerDimens.iconButton,
    clickModifier: Modifier? = null,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val colors = PlayerTheme.colors
    val background =
        when {
            active -> colors.selection
            hovered && enabled -> colors.raised
            else -> Color.Transparent
        }
    Tooltip(description, modifier) {
        Box(
            Modifier
                .size(size)
                .clip(PlayerShape)
                .hoverable(interaction)
                .background(background)
                .then(
                    when {
                        !enabled -> Modifier
                        clickModifier != null -> clickModifier
                        else -> Modifier.clickable(onClick = onClick)
                    },
                ).alpha(if (enabled) 1f else 0.4f),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, description)
        }
    }
}

@Composable
fun PrimaryButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    DefaultButton(onClick = onClick, modifier = modifier, enabled = enabled) { JewelText(text) }
}

@Composable
fun SecondaryButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    OutlinedButton(onClick = onClick, modifier = modifier, enabled = enabled) { JewelText(text) }
}

@Composable
fun PlayerSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    enabled: Boolean = true,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    Slider(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        valueRange = valueRange,
        steps = steps,
        onValueChangeFinished = onValueChangeFinished,
    )
}

@Composable
fun CheckboxRow(
    text: String,
    checked: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    JewelCheckboxRow(
        text = text,
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
        enabled = enabled,
    )
}

/** A single-line IntelliJ text field over a plain `String` value. */
@Composable
fun TextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
) {
    val state = rememberSyncedState(value, onValueChange)
    JewelTextField(
        state = state,
        modifier = modifier,
        placeholder = placeholder?.let { { JewelText(it, color = PlayerTheme.colors.textMuted) } },
    )
}

/** An IntelliJ combo box over [options]. */
@Composable
fun <T> Choice(
    options: List<T>,
    selected: T,
    name: (T) -> String,
    modifier: Modifier = Modifier,
    onSelect: (T) -> Unit,
) {
    ListComboBox(
        items = options.map(name),
        selectedIndex = options.indexOf(selected).coerceAtLeast(0),
        onSelectedItemChange = { index -> options.getOrNull(index)?.let(onSelect) },
        modifier = modifier,
    )
}

@Composable
fun HorizontalDivider(modifier: Modifier = Modifier) {
    JewelDivider(Orientation.Horizontal, modifier, color = PlayerTheme.colors.border)
}

@Composable
fun VerticalDivider(modifier: Modifier = Modifier) {
    JewelDivider(Orientation.Vertical, modifier, color = PlayerTheme.colors.border)
}

/** A titled group of controls in a pane or a tool window. */
@Composable
fun Section(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(PlayerDimens.gap)) {
        Text(title, style = PlayerTheme.typography.heading)
        content()
    }
}

/** A label column, then its value or control. */
@Composable
fun LabeledRow(
    label: String,
    modifier: Modifier = Modifier,
    labelWidth: Dp = 120.dp,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PlayerDimens.gap),
    ) {
        Text(
            label,
            Modifier.size(width = labelWidth, height = 20.dp),
            color = PlayerTheme.colors.textMuted,
            maxLines = 1,
        )
        content()
    }
}

/** A menu of [items] anchored below its parent, shown while [expanded]. */
@Composable
fun PopupMenu(
    expanded: Boolean,
    items: List<MenuAction?>,
    onDismissRequest: () -> Unit,
) {
    if (!expanded) return
    JewelPopupMenu(
        onDismissRequest = {
            onDismissRequest()
            true
        },
        horizontalAlignment = Alignment.Start,
    ) {
        menuItems(items, onDismissRequest)
    }
}

private fun MenuScope.menuItems(
    items: List<MenuAction?>,
    close: () -> Unit,
) {
    items.forEach { item ->
        if (item == null) {
            separator()
        } else {
            selectableItem(
                selected = item.selected,
                enabled = item.enabled,
                onClick = {
                    close()
                    item.onClick()
                },
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    JewelText(item.text)
                    item.shortcut?.let { JewelText(it, color = Color.Gray) }
                }
            }
        }
    }
}

/** Padding of a pane's content. */
fun Modifier.pagePadding(): Modifier = padding(PlayerDimens.page)

@Composable
private fun rememberSyncedState(
    value: String,
    onValueChange: (String) -> Unit,
): TextFieldState {
    val state = rememberTextFieldState(value)
    val latestValue by rememberUpdatedState(value)
    val latestOnChange by rememberUpdatedState(onValueChange)
    LaunchedEffect(value) {
        if (state.text.toString() != value) state.setTextAndPlaceCursorAtEnd(value)
    }
    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() }.collect { text -> if (text != latestValue) latestOnChange(text) }
    }
    return state
}
