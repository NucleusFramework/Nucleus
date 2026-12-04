import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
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
import dev.nucleusframework.autolaunch.AutoLaunch
import dev.nucleusframework.core.runtime.ExecutableRuntime
import dev.nucleusframework.core.runtime.NucleusApp
import dev.nucleusframework.darkmodedetector.isSystemInDarkMode
import dev.nucleusframework.scheduler.DesktopTaskScheduler
import dev.nucleusframework.updater.UpdaterConfig
import dev.nucleusframework.window.material.MaterialDecoratedWindow
import dev.nucleusframework.window.material.MaterialTitleBar
import java.util.Properties

private data class InjectionSnapshot(
    val runtime: String,
    val appId: String,
    val appName: String?,
    val version: String?,
    val configured: Boolean,
    val executableType: String,
    val updaterVersion: String,
    val autoLaunchState: String,
    val schedulerAvailable: Boolean,
    val scheduledTasks: Int,
    val idleGc: Boolean,
    val partialRedraw: Boolean,
    val mallocArenaMax: String?,
)

private fun readInjectionSnapshot(): InjectionSnapshot {
    val props = Properties()
    NucleusApp::class.java.classLoader
        ?.getResourceAsStream("nucleus/nucleus-app.properties")
        ?.use { props.load(it) }

    val idleGc =
        System.getProperty("nucleus.optimization.idleGc") == "true" ||
            props.getProperty("optimization.idleGc") == "true"
    val partialRedraw =
        System.getProperty("nucleus.tao.partialRedraw") == "true" ||
            props.getProperty("optimization.partialRedraw") == "true"
    val mallocArenaMax =
        System.getProperty("nucleus.optimization.mallocArenaMax")
            ?: props.getProperty("optimization.mallocArenaMax")

    val updaterVersion = runCatching { UpdaterConfig().currentVersion }.getOrElse { "error:${it.message}" }
    val autoLaunchState = runCatching { AutoLaunch.state().name }.getOrElse { "error:${it.message}" }
    val schedulerAvailable = runCatching { DesktopTaskScheduler.isAvailable() }.getOrDefault(false)
    val scheduledTasks =
        if (schedulerAvailable) {
            runCatching { DesktopTaskScheduler.getAllTasks().size }.getOrDefault(0)
        } else {
            0
        }

    val runtime =
        if (ExecutableRuntime.isGraalVmNativeImage) {
            "GraalVM Native Image"
        } else {
            "JVM ${System.getProperty("java.version")}"
        }

    return InjectionSnapshot(
        runtime = runtime,
        appId = NucleusApp.appId,
        appName = NucleusApp.appName,
        version = NucleusApp.version,
        configured = NucleusApp.isConfigured,
        executableType = ExecutableRuntime.type().name,
        updaterVersion = updaterVersion,
        autoLaunchState = autoLaunchState,
        schedulerAvailable = schedulerAvailable,
        scheduledTasks = scheduledTasks,
        idleGc = idleGc,
        partialRedraw = partialRedraw,
        mallocArenaMax = mallocArenaMax,
    )
}

fun main(args: Array<String>) {
    if ("--smoke-test" in args) {
        val snap = readInjectionSnapshot()
        println(
            "KOTLIN_TOOLCHAIN_NUCLEUS_OK runtime=${snap.runtime} " +
                "native=${ExecutableRuntime.isGraalVmNativeImage} " +
                "configured=${snap.configured} appId=${snap.appId} version=${snap.version} " +
                "type=${snap.executableType} updaterVer=${snap.updaterVersion} " +
                "autoLaunch=${snap.autoLaunchState} scheduler=${snap.schedulerAvailable} " +
                "idleGc=${snap.idleGc} partialRedraw=${snap.partialRedraw} " +
                "mallocArenaMax=${snap.mallocArenaMax}",
        )
        return
    }

    nucleusApplication(args) {
        val systemDark = isSystemInDarkMode()
        var themeOverride by remember { mutableStateOf<Boolean?>(null) }
        val isDark = themeOverride ?: systemDark
        var clicks by remember { mutableIntStateOf(0) }
        val snap = remember { readInjectionSnapshot() }
        val windowState = rememberWindowState(size = DpSize(780.dp, 540.dp))

        MaterialTheme(colorScheme = if (isDark) darkColorScheme() else lightColorScheme()) {
            MaterialDecoratedWindow(
                onCloseRequest = ::exitApplication,
                state = windowState,
                title = "Nucleus × Kotlin Toolchain",
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    MaterialTitleBar { _ ->
                        Text(
                            text = "Nucleus × Kotlin Toolchain (${snap.runtime})",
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
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "${snap.runtime} · ${System.getProperty("os.name")} (${System.getProperty("os.arch")})",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(16.dp))
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = "Nucleus Injected Metadata & Plugins",
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    Text(
                                        text = "NucleusApp: id=${snap.appId}, version=${snap.version}, configured=${snap.configured}",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Text(
                                        text = "ExecutableRuntime: type=${snap.executableType}, native=${ExecutableRuntime.isGraalVmNativeImage}",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Text(
                                        text = "UpdaterConfig: currentVersion=${snap.updaterVersion}",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Text(
                                        text = "AutoLaunch: state=${snap.autoLaunchState} · Scheduler: available=${snap.schedulerAvailable} (tasks=${snap.scheduledTasks})",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Text(
                                        text = "Optimizations: idleGc=${snap.idleGc}, partialRedraw=${snap.partialRedraw}, mallocArenaMax=${snap.mallocArenaMax}",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                            Spacer(Modifier.height(20.dp))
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
