package dev.nucleusframework.player.app

import dev.nucleusframework.application.nucleusApplication
import dev.nucleusframework.player.app.shell.PlayerApp
import dev.zacsweers.metro.createGraph
import java.io.File

/** `NucleusPlayer [file or URL]…`: what is given on the command line plays at once. */
fun main(args: Array<String>) {
    val graph = createGraph<PlayerGraph>()
    val media =
        args.filter { arg -> !arg.startsWith("-") && (arg.contains("://") || File(arg).exists()) }.map { arg ->
            if (arg.contains("://")) arg else File(arg).absolutePath
        }
    nucleusApplication(args) {
        PlayerApp(graph, media)
    }
}
