package dev.nucleusframework.pdf

internal actual fun evalJs(source: String): Unit = js("eval(source)")
