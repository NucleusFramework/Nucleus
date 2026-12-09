package dev.nucleusframework.pdf

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The open document's outline ([PdfReaderState.outline]) as an indented list: a click on a
 * bookmark goes to its page ([PdfReaderState.goToPage], which [PdfReader] follows) or opens its
 * URI. [onBookmarkClick] runs first; return `true` to consume the click. [item] draws one
 * bookmark at its [depth]; the default is a line of plain text in [textStyle].
 */
@Composable
public fun PdfOutline(
    state: PdfReaderState,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(8.dp),
    indent: Dp = 16.dp,
    textStyle: TextStyle = TextStyle(color = Color.Black),
    onBookmarkClick: ((PdfBookmark) -> Boolean)? = null,
    item: (@Composable (bookmark: PdfBookmark, depth: Int) -> Unit)? = null,
) {
    val uriHandler = LocalUriHandler.current
    val rows = remember(state.outline) { flatten(state.outline) }
    LazyColumn(modifier, contentPadding = contentPadding) {
        items(rows) { (bookmark, depth) ->
            val clickable =
                Modifier.fillMaxWidth().clickable {
                    if (onBookmarkClick?.invoke(bookmark) == true) return@clickable
                    when {
                        bookmark.pageIndex >= 0 -> state.goToPage(bookmark.pageIndex)
                        bookmark.uri != null -> bookmark.uri?.let { uri -> runCatching { uriHandler.openUri(uri) } }
                    }
                }
            if (item != null) {
                Box(clickable.padding(start = indent * depth)) { item(bookmark, depth) }
            } else {
                BasicText(
                    bookmark.title,
                    clickable.padding(start = indent * depth, top = 4.dp, bottom = 4.dp),
                    style = textStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun flatten(
    bookmarks: List<PdfBookmark>,
    depth: Int = 0,
    out: MutableList<Pair<PdfBookmark, Int>> = ArrayList(),
): List<Pair<PdfBookmark, Int>> {
    for (bookmark in bookmarks) {
        out += bookmark to depth
        flatten(bookmark.children, depth + 1, out)
    }
    return out
}
