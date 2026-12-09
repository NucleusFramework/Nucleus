package dev.nucleusframework.pdf

internal actual fun tortureSetting(name: String): String? =
    System.getProperty("nucleus.pdf.torture.$name")?.ifEmpty {
        null
    }
