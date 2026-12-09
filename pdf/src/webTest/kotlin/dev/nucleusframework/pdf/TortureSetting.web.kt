package dev.nucleusframework.pdf

// No way to pass a setting into the Karma page: a random seed, printed. kotlin.random is the same
// generator everywhere, so a seed found here replays on the JVM (-PpdfSeed).
internal actual fun tortureSetting(name: String): String? = null
