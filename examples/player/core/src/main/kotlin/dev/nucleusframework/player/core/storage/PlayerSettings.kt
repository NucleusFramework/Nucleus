package dev.nucleusframework.player.core.storage

import dev.nucleusframework.core.runtime.Platform
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.logging.Level
import java.util.logging.Logger

/** What the player remembers from one launch to the next. */
@Serializable
data class PlayerSettings(
    val volume: Float = 1f,
    val playlist: List<String> = emptyList(),
    val currentIndex: Int = 0,
    val repeat: String = "OFF",
    val shuffle: Boolean = false,
    val sidebarVisible: Boolean = true,
    val equalizerDb: List<Float> = emptyList(),
    val loudnessDb: Float = 0f,
    val recentUrls: List<String> = emptyList(),
)

/** [PlayerSettings] in `settings.json` under the OS's app data directory. */
@SingleIn(AppScope::class)
@Inject
class SettingsStore {
    private val json =
        Json {
            ignoreUnknownKeys = true
            prettyPrint = true
        }
    private val file: File = File(dataDirectory(), "settings.json")

    @Volatile
    var current: PlayerSettings = read()
        private set

    /** Applies [change] and writes the result (small file, written whole). */
    @Synchronized
    fun update(change: (PlayerSettings) -> PlayerSettings) {
        val next = change(current)
        if (next == current) return
        current = next
        runCatching {
            file.parentFile.mkdirs()
            file.writeText(json.encodeToString(PlayerSettings.serializer(), next))
        }.onFailure { Logger.getLogger(SettingsStore::class.java.name).log(Level.WARNING, "cannot save $file", it) }
    }

    private fun read(): PlayerSettings =
        runCatching {
            json.decodeFromString(
                PlayerSettings.serializer(),
                file.readText(),
            )
        }.getOrDefault(PlayerSettings())

    private fun dataDirectory(): File {
        val home = System.getProperty("user.home")
        return when (Platform.Current) {
            Platform.Windows -> File(System.getenv("APPDATA") ?: home, "NucleusPlayer")
            Platform.MacOS -> File(home, "Library/Application Support/NucleusPlayer")
            else ->
                File(
                    System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() } ?: "$home/.local/share",
                    "nucleus-player",
                )
        }
    }
}
