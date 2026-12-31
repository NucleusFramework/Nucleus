package dev.nucleusframework.graalvm

/**
 * System properties captured while `native-image` builds the image.
 *
 * `-D` options given to `native-image` exist only at build time: the running image does not see
 * them. This object is initialized at build time (see this module's `native-image.properties`), so
 * its fields keep the build-time values; on the JVM they simply read the current properties.
 */
internal object BuildTimeProperties {
    /**
     * `-Dnucleus.graalvm.headless=true` at build time, which `graalvm { headless = true }` passes.
     *
     * Never `java.awt.headless`: the `native-image` builder JVM always runs with it set to `true`,
     * whatever the app asked for (#1025).
     */
    @JvmField
    val headless: Boolean = System.getProperty(BUILD_HEADLESS_PROPERTY).toBoolean()

    /**
     * `-Dnucleus.noJavaDesktop=true` at build time, which `nucleusOptimization { noJavaDesktop = true }`
     * passes (`docs/internals/no-java-desktop.md`): the image has no AWT to initialize.
     */
    @JvmField
    val noJavaDesktop: Boolean = System.getProperty(BUILD_NO_JAVA_DESKTOP_PROPERTY).toBoolean()

    const val BUILD_HEADLESS_PROPERTY: String = "nucleus.graalvm.headless"

    const val BUILD_NO_JAVA_DESKTOP_PROPERTY: String = "nucleus.noJavaDesktop"

    const val HEADLESS_PROPERTY: String = "java.awt.headless"
}
