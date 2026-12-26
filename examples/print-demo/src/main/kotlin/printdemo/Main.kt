package printdemo

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.rememberWindowState
import dev.nucleusframework.application.DecoratedWindow
import dev.nucleusframework.application.LocalNucleusWindow
import dev.nucleusframework.application.nucleusApplication
import dev.nucleusframework.application.print
import dev.nucleusframework.document.buildXps
import dev.nucleusframework.print.PrintException
import dev.nucleusframework.print.PrintScaling
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * With `auto` as argument it opens the dialog by itself, and prints what became of it for the E2E to read. With
 * `xps <file>` it only writes the pages, as Windows prints them: the fixture of the native bridge's test.
 */
fun main(args: Array<String>) {
    if (args.firstOrNull() == "xps") return File(args[1]).writeBytes(buildXps { drawSample() })
    nucleusApplication(args) {
        DecoratedWindow(
            onCloseRequest = ::exitApplication,
            title = "Print Demo",
            state = rememberWindowState(width = 640.dp, height = 360.dp),
        ) {
            val window = LocalNucleusWindow.current
            val scope = rememberCoroutineScope()
            var scaling by remember { mutableStateOf(PrintScaling.ShrinkToFit) }
            var status by remember { mutableStateOf("Six pages: A4 with one lying down, B5, A3") }

            suspend fun print() {
                status = "…"
                status =
                    try {
                        window.print("Print Demo", scaling) { drawSample() }.name
                    } catch (e: PrintException) {
                        "${e.error}: ${e.message}"
                    }
                println("E2E result=$status")
            }
            MaterialTheme {
                Column(
                    Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (choice in PrintScaling.entries) {
                            FilterChip(choice == scaling, { scaling = choice }, { Text(choice.name) })
                        }
                    }
                    Button({ scope.launch { print() } }) { Text("Print…") }
                    Text(status, color = MaterialTheme.colorScheme.onBackground)
                }
            }
            if ("auto" in args) {
                LaunchedEffect(Unit) {
                    delay(2000)
                    print()
                }
            }
        }
    }
}
