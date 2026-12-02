package dev.nucleusframework.player.app

import dev.nucleusframework.player.core.engine.PlayerEngine
import dev.nucleusframework.player.core.feature.Feature
import dev.nucleusframework.player.core.shell.ShellCommands
import dev.nucleusframework.player.core.storage.SettingsStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.DependencyGraph
import dev.zacsweers.metro.Multibinds
import dev.zacsweers.metrox.viewmodel.ViewModelGraph

/** The whole player: every feature, gateway and ViewModel contributed to [AppScope]. */
@DependencyGraph(AppScope::class)
interface PlayerGraph : ViewModelGraph {
    @Multibinds(allowEmpty = true)
    val features: Set<Feature>

    val commands: ShellCommands
    val engine: PlayerEngine
    val settings: SettingsStore
}
