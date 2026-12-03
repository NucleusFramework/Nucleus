import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.rememberWindowState
import dev.nucleusframework.application.nucleusApplication
import dev.nucleusframework.darkmodedetector.isSystemInDarkMode
import dev.nucleusframework.window.material.MaterialDecoratedWindow
import dev.nucleusframework.window.material.MaterialTitleBar

fun main(args: Array<String>) {
    if ("--smoke-test" in args) {
        val javaVersion = System.getProperty("java.version")
        val osName = System.getProperty("os.name")
        val osArch = System.getProperty("os.arch")
        println("KOTLIN_TOOLCHAIN_NUCLEUS_OK java=$javaVersion os=$osName arch=$osArch")
        return
    }

    nucleusApplication(args) {
        val systemDark = isSystemInDarkMode()
        var themeOverride by remember { mutableStateOf<Boolean?>(null) }
        val isDark = themeOverride ?: systemDark
        var clicks by remember { mutableIntStateOf(0) }
        val windowState = rememberWindowState(size = DpSize(760.dp, 480.dp))

        MaterialTheme(colorScheme = if (isDark) darkColorScheme() else lightColorScheme()) {
            MaterialDecoratedWindow(
                onCloseRequest = ::exitApplication,
                state = windowState,
                title = "Nucleus × Kotlin Toolchain",
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    MaterialTitleBar { _ ->
                        Text(
                            text = "Nucleus × Kotlin Toolchain",
                            style = MaterialTheme.typography.titleSmall,
                        )
                    }
                    Surface(modifier = Modifier.weight(1f).fillMaxSize()) {
                        Column(
                            modifier = Modifier.fillMaxSize().padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                text = "Built with Kotlin Toolchain",
                                style = MaterialTheme.typography.headlineMedium,
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = "nucleusApplication + MaterialDecoratedWindow · Packaged with Nucleus CLI",
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Spacer(Modifier.height(16.dp))
                            Text(
                                text =
                                    "JVM ${System.getProperty("java.version")} · " +
                                        "${System.getProperty("os.name")} (${System.getProperty("os.arch")})",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(24.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Button(onClick = { clicks++ }) {
                                    Text(if (clicks == 0) "Click me" else "Clicked $clicks times")
                                }
                                FilledTonalButton(onClick = { themeOverride = !isDark }) {
                                    Text(if (isDark) "Switch to Light" else "Switch to Dark")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
