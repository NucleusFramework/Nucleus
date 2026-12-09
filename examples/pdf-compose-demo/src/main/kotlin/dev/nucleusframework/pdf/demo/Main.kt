package dev.nucleusframework.pdf.demo

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.rememberWindowState
import dev.nucleusframework.application.Window
import dev.nucleusframework.application.nucleusApplication
import dev.nucleusframework.pdf.PdfError
import dev.nucleusframework.pdf.PdfOutline
import dev.nucleusframework.pdf.PdfReader
import dev.nucleusframework.pdf.PdfReaderState
import dev.nucleusframework.pdf.PdfThumbnail
import dev.nucleusframework.pdf.rememberPdfReaderState
import io.github.vinceglb.filekit.FileKit
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.openFilePicker
import io.github.vinceglb.filekit.dialogs.openFileSaver
import io.github.vinceglb.filekit.name
import io.github.vinceglb.filekit.readBytes
import io.github.vinceglb.filekit.write
import kotlinx.coroutines.launch
import java.io.File

/** Opens the PDF given as first argument, or waits for one picked with "Open…". */
fun main(args: Array<String>) {
    val initial = args.firstOrNull()?.let(::File)
    nucleusApplication(args = args, enableSingleInstance = false) {
        Window(
            onCloseRequest = ::exitApplication,
            title = "Nucleus PDF Reader",
            state = rememberWindowState(width = 1100.dp, height = 800.dp),
        ) {
            MaterialTheme(colorScheme = darkColorScheme()) {
                ReaderScreen(initial)
            }
        }
    }
}

/** A document's bytes and name, kept so a password can be retried without picking it again. */
private class Loaded(
    val name: String,
    val bytes: ByteArray,
)

@Composable
private fun ReaderScreen(initial: File?) {
    val state = rememberPdfReaderState()
    val scope = rememberCoroutineScope()
    var loaded by remember { mutableStateOf<Loaded?>(null) }

    fun open(
        document: Loaded,
        password: String? = null,
    ) {
        loaded = document
        scope.launch { state.open(document.bytes, password) }
    }

    LaunchedEffect(initial) {
        if (initial != null) open(Loaded(initial.name, initial.readBytes()))
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(
            Modifier.fillMaxWidth().padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Button(onClick = {
                scope.launch {
                    val file = FileKit.openFilePicker(type = FileKitType.File(listOf("pdf"))) ?: return@launch
                    open(Loaded(file.name, file.readBytes()))
                }
            }) { Text("Open…") }
            Button(enabled = state.pageCount > 0, onClick = {
                scope.launch {
                    val bytes = state.save() ?: return@launch
                    val name = loaded?.name?.removeSuffix(".pdf") ?: "document"
                    FileKit.openFileSaver(suggestedName = "$name-edited", extension = "pdf")?.write(bytes)
                }
            }) { Text(if (state.isModified) "Save… *" else "Save…") }
            val title = state.metadata.title ?: loaded?.name ?: "No document"
            Text(
                "$title — ${state.pageCount} pages",
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.weight(1f),
            )
            SearchBar(state)
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                state.isLoading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                state.error is PdfError.PasswordRequired ->
                    PasswordPrompt(Modifier.align(Alignment.Center)) { password ->
                        loaded?.let { open(it, password) }
                    }
                state.error != null ->
                    Text(
                        state.error?.message.orEmpty(),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.align(Alignment.Center),
                    )
                state.pageCount > 0 -> Document(state)
            }
        }
    }
}

/** Search the whole document: Enter finds, the arrows walk the matches, which PdfReader highlights. */
@Composable
private fun SearchBar(state: PdfReaderState) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    OutlinedTextField(
        value = query,
        onValueChange = {
            query = it
            scope.launch { state.search(it) }
        },
        singleLine = true,
        placeholder = { Text("Search") },
        modifier = Modifier.width(220.dp),
    )
    val count = state.searchResults.size
    Text(
        if (count == 0) "" else "${state.currentSearchResult + 1}/$count",
        color = MaterialTheme.colorScheme.onBackground,
    )
    TextButton(enabled = count > 0, onClick = { state.previousSearchResult() }) { Text("↑") }
    TextButton(enabled = count > 0, onClick = { state.nextSearchResult() }) { Text("↓") }
    TextButton(enabled = count > 0, onClick = {
        scope.launch { state.searchResults.forEach { state.markText(it) } }
    }) { Text("Highlight all") }
}

@Composable
private fun Document(state: PdfReaderState) {
    Row(Modifier.fillMaxSize()) {
        if (state.outline.isNotEmpty()) {
            PdfOutline(
                state = state,
                modifier = Modifier.width(200.dp).fillMaxHeight(),
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onBackground),
            )
        }
        LazyColumn(
            Modifier.width(140.dp).fillMaxHeight().padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items((0 until state.pageCount).toList(), key = { it }) { page ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    PdfThumbnail(state = state, pageIndex = page, modifier = Modifier.fillMaxWidth())
                    Text("${page + 1}", color = MaterialTheme.colorScheme.onBackground)
                }
            }
        }
        PdfReader(state = state, modifier = Modifier.weight(1f).fillMaxHeight(), selectableText = true)
    }
}

@Composable
private fun PasswordPrompt(
    modifier: Modifier,
    onSubmit: (String) -> Unit,
) {
    val password = rememberTextFieldState()
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text("This PDF is password-protected", color = MaterialTheme.colorScheme.onBackground)
        OutlinedSecureTextField(state = password, modifier = Modifier.padding(vertical = 8.dp))
        Button(onClick = { onSubmit(password.text.toString()) }) { Text("Unlock") }
    }
}
