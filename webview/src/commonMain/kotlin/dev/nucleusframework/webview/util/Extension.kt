package dev.nucleusframework.webview.util

/**
 * True when the pair is null or both values equal the `Int` `0` (a `0.0` or `0L` is not zero, since
 * [Number] equality is type-sensitive).
 */
public fun Pair<Number, Number>?.isZero(): Boolean = this == null || (first == 0 && second == 0)

/** Negation of [isZero]. */
public fun Pair<Number, Number>?.notZero(): Boolean = !isZero()
