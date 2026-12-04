package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.MacWidgetsSettings
import org.junit.Assert.assertThrows
import org.junit.Test

class MacWidgetsPackagingTest {
    @Test
    fun rejectsBadKindsAndTooManyWidgets() {
        assertThrows(IllegalArgumentException::class.java) { MacWidgetsSettings().widget("2bad") { } }
        val many = MacWidgetsSettings()
        repeat(16) { many.widget("W$it") { } }
        assertThrows(IllegalArgumentException::class.java) { many.widget("W16") { } }
    }
}
