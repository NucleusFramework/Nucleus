package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.NucleusExtension
import org.gradle.api.Project
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * #1081: declaring `macOS { widgets { } }` must not make the packaging tasks fail to realize.
 * The widget extension task used to be registered on first use, from a packaging task's
 * configuration action, where Gradle refuses to register another task.
 */
class MacWidgetsTaskRegistrationTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun packagingTasksRealizeWithMacWidgets() {
        val project = projectWithMacWidgets(graalvm = false)

        // Realizes every packaging task (default and release), as `createDistributable` does.
        project.tasks.forEach { }

        assertTrue("prepareMacWidgetsExtension" in project.tasks.names)
        assertTrue("prepareReleaseMacWidgetsExtension" in project.tasks.names)
    }

    @Test
    fun graalvmPackagingTasksRealizeWithMacWidgets() {
        val project = projectWithMacWidgets(graalvm = true)

        project.tasks.forEach { }

        assertTrue("prepareMacWidgetsExtension" in project.tasks.names)
    }

    private fun projectWithMacWidgets(graalvm: Boolean): Project {
        val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
        project.plugins.apply("org.jetbrains.kotlin.jvm")
        project.plugins.apply("dev.nucleusframework")
        project.extensions.getByType(NucleusExtension::class.java).application {
            it.mainClass = "demo.MainKt"
            it.graalvm.isEnabled.set(graalvm)
            it.nativeDistributions { dist ->
                dist.macOS { mac ->
                    mac.bundleID = "demo.repro"
                    mac.widgets { widgets -> widgets.widget("Counter") { w -> w.displayName = "Counter" } }
                }
            }
        }
        (project as ProjectInternal).evaluate()
        return project
    }
}
