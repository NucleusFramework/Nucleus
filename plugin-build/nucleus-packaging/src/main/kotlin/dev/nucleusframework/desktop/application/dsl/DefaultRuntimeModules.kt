@file:Suppress("MatchingDeclarationName")

package dev.nucleusframework.desktop.application.dsl

/** Default JPMS modules bundled in Nucleus JVM runtime images. */
public val DEFAULT_RUNTIME_MODULES: List<String> =
    listOf(
        "java.base",
        "java.desktop",
        "java.logging",
        "java.net.http",
        "jdk.accessibility",
        "jdk.crypto.ec",
        // sun.misc.Unsafe — required by JNA, Jewel and many common libraries
        "jdk.unsupported",
    )
