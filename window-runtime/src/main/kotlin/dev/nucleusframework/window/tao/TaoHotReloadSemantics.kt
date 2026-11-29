package dev.nucleusframework.window.tao

import androidx.compose.ui.semantics.AccessibilityAction
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString

/*
 * The semantic tree and UI actions Compose Hot Reload's MCP asks a window for (#972), read from a Tao window's own
 * SemanticsOwners. Hot Reload builds both in `hot-reload-runtime-jvm` from an AWT window's accessibility tree, which
 * a Tao window does not have; the JSON shape and the error messages below are the same, so the MCP's clients see no
 * difference. Compose types only: this file is loaded whether or not hot reload is active.
 */

/** The placed roots of [owners]: the window's content first, then its open dialogs and popups. */
internal fun semanticsRoots(owners: List<SemanticsOwner>): List<SemanticsNode> =
    owners
        .map { it.rootSemanticsNode }
        .filter { it.layoutInfo.isPlaced && it.layoutInfo.isAttached }
        .distinctBy { it.id }

/** One root as an object, several as an array, none as an error object — Hot Reload's `renderSemanticForest`. */
internal fun semanticForestJson(roots: List<SemanticsNode>): String =
    when (roots.size) {
        0 -> """{"error":"No semantic owners available"}"""
        1 -> buildString { appendNode(roots[0]) }
        else -> roots.joinToString(",", "[", "]") { root -> buildString { appendNode(root) } }
    }

/** A UI action Hot Reload's MCP can ask for, decoupled from the agent's message classes. */
internal sealed interface TaoUiAction {
    data object Click : TaoUiAction

    data object LongClick : TaoUiAction

    data class SetText(
        val text: String,
    ) : TaoUiAction

    data class ScrollBy(
        val deltaX: Float,
        val deltaY: Float,
    ) : TaoUiAction

    data class ScrollToIndex(
        val index: Int,
    ) : TaoUiAction
}

/** Runs [action] on node [nodeId] of [roots]: `null` on success, else why it failed. */
internal fun performUiAction(
    roots: List<SemanticsNode>,
    nodeId: Int,
    action: TaoUiAction,
): String? {
    if (roots.isEmpty()) return "No semantic owners available"
    val node = roots.firstNotNullOfOrNull { it.findById(nodeId) } ?: return "Node $nodeId not found"
    val config = node.config

    fun <T : Function<Boolean>> invoke(
        key: SemanticsPropertyKey<AccessibilityAction<T>>,
        name: String,
        call: (T) -> Boolean,
    ): String? {
        val semanticsAction = config.getOrNull(key) ?: return "Node $nodeId does not support $name"
        val lambda = semanticsAction.action ?: return "Node $nodeId has $name action without a handler"
        return if (call(lambda)) null else "$name action returned false on node $nodeId"
    }

    return when (action) {
        TaoUiAction.Click -> invoke(SemanticsActions.OnClick, "onClick") { it() }
        TaoUiAction.LongClick -> invoke(SemanticsActions.OnLongClick, "onLongClick") { it() }
        is TaoUiAction.SetText -> invoke(SemanticsActions.SetText, "SetText") { it(AnnotatedString(action.text)) }
        is TaoUiAction.ScrollBy -> invoke(SemanticsActions.ScrollBy, "ScrollBy") { it(action.deltaX, action.deltaY) }
        is TaoUiAction.ScrollToIndex -> invoke(SemanticsActions.ScrollToIndex, "ScrollToIndex") { it(action.index) }
    }
}

private fun SemanticsNode.findById(id: Int): SemanticsNode? {
    if (this.id == id) return this
    for (child in children) child.findById(id)?.let { return it }
    return null
}

/** Writes one JSON object's members into [out], commas included; the braces are the caller's. */
private class JsonObjectWriter(
    private val out: StringBuilder,
) {
    private var first = true

    fun key(name: String): StringBuilder {
        if (!first) out.append(',')
        first = false
        return out.append('"').append(name).append("\":")
    }

    fun string(
        name: String,
        value: String,
    ) {
        key(name).appendJsonString(value)
    }

    fun raw(
        name: String,
        value: String,
    ) {
        key(name).append(value)
    }
}

private fun StringBuilder.appendJsonString(value: String): StringBuilder {
    append('"')
    for (c in value) {
        when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
    }
    return append('"')
}

private fun JsonObjectWriter.scrollRange(
    name: String,
    range: ScrollAxisRange,
) {
    val reversed = if (range.reverseScrolling) ""","reversed":true""" else ""
    raw(name, """{"offset":${range.value().toInt()},"max":${range.maxValue().toInt()}$reversed}""")
}

private fun StringBuilder.appendNode(node: SemanticsNode) {
    append('{')
    with(JsonObjectWriter(this)) {
        raw("id", node.id.toString())
        properties(node.config)
        with(node.boundsInWindow) {
            raw(
                "bounds",
                """{"x":${left.toInt()},"y":${top.toInt()},"width":${(right - left).toInt()},""" +
                    """"height":${(bottom - top).toInt()}}""",
            )
        }
        val children = node.children
        if (children.isNotEmpty()) {
            key("children").append('[')
            children.forEachIndexed { i, child ->
                if (i > 0) append(',')
                appendNode(child)
            }
            append(']')
        }
    }
    append('}')
}

/** A node's content: what it says, its state, its flags, what it can do. */
private fun JsonObjectWriter.properties(config: SemanticsConfiguration) {
    texts(config)
    state(config)
    if (SemanticsActions.ScrollBy in config || SemanticsActions.ScrollToIndex in config) {
        config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange)?.let { scrollRange("scrollX", it) }
        config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.let { scrollRange("scrollY", it) }
    }
    val actions =
        buildList {
            if (SemanticsActions.OnClick in config) add("\"onClick\"")
            if (SemanticsActions.OnLongClick in config) add("\"onLongClick\"")
        }
    if (actions.isNotEmpty()) raw("actions", actions.joinToString(",", "[", "]"))
}

private fun JsonObjectWriter.texts(config: SemanticsConfiguration) {
    config.getOrNull(SemanticsProperties.Role)?.let { string("role", it.toString()) }
    config.getOrNull(SemanticsProperties.Text)?.takeIf { it.isNotEmpty() }?.let { texts ->
        string("text", texts.joinToString(" ") { it.text })
    }
    config.getOrNull(SemanticsProperties.EditableText)?.takeIf { it.text.isNotEmpty() }?.let {
        string("editableText", it.text)
    }
    config.getOrNull(SemanticsProperties.ContentDescription)?.takeIf { it.isNotEmpty() }?.let {
        string("contentDescription", it.joinToString(", "))
    }
    config.getOrNull(SemanticsProperties.TestTag)?.let { string("testTag", it) }
    config.getOrNull(SemanticsProperties.StateDescription)?.let { string("stateDescription", it) }
}

private fun JsonObjectWriter.state(config: SemanticsConfiguration) {
    config.getOrNull(SemanticsProperties.ToggleableState)?.let { string("toggleableState", it.toString()) }
    config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.let { info ->
        raw(
            "progressBar",
            """{"value":${info.current},"range":[${info.range.start},${info.range.endInclusive}],""" +
                """"steps":${info.steps}}""",
        )
    }
    config.getOrNull(SemanticsProperties.Error)?.let { string("error", it) }
    config.getOrNull(SemanticsProperties.Selected)?.let { raw("selected", it.toString()) }
    config.getOrNull(SemanticsProperties.Focused)?.let { raw("focused", it.toString()) }
    if (SemanticsProperties.Disabled in config) raw("enabled", "false")
    if (SemanticsProperties.Heading in config) raw("heading", "true")
    if (SemanticsProperties.IsDialog in config) raw("isDialog", "true")
    if (SemanticsProperties.IsPopup in config) raw("isPopup", "true")
    if (SemanticsProperties.Password in config) raw("password", "true")
}
