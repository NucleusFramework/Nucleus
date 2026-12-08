package dev.nucleusframework.pdf

internal actual fun evalJs(source: String) {
    val src = source
    js("eval(src)")
}
