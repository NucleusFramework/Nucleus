package dev.nucleusframework.core.runtime

/**
 * Prototype (`docs/internals/no-java-desktop.md`): `true` without `java.desktop`. The plugin
 * initializes it at build time in a native image built for `nucleusOptimization { noJavaDesktop }`
 * (`-Dnucleus.noJavaDesktop=true`), where the field is then a constant that removes the AWT
 * branches it guards.
 */
internal object NoJavaDesktopFlag {
    @JvmField
    val isAbsent: Boolean =
        System.getProperty("nucleus.noJavaDesktop").toBoolean() ||
            ModuleLayer.boot().findModule("java.desktop").isEmpty
}
