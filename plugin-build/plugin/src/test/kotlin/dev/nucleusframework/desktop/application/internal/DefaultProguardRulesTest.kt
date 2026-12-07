package dev.nucleusframework.desktop.application.internal

import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultProguardRulesTest {
    private val rules: String by lazy {
        requireNotNull(
            javaClass.classLoader.getResource("nucleus-default-compose-desktop-rules.pro"),
        ) { "nucleus-default-compose-desktop-rules.pro not found on test classpath" }.readText()
    }

    /**
     * #1040: `nucleus_jni_clear_exception` (`native-common/nucleus_jni.h`) and the Rust bridges
     * resolve `JniExceptionReporter.report(Throwable)` by name. No JVM code calls it, so without
     * a keep rule ProGuard strips it and native callback exceptions fall back to stderr.
     */
    @Test
    fun `default ProGuard rules keep JniExceptionReporter report for native exception reporting`() {
        val normalized = rules.replace(Regex("\\s+"), " ")
        assertTrue(
            "Default ProGuard rules must keep JniExceptionReporter.report(Throwable)",
            normalized.contains(
                "-keep class dev.nucleusframework.core.runtime.JniExceptionReporter { " +
                    "public static void report(java.lang.Throwable); }",
            ),
        )
    }
}
