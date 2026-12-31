package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.NucleusExtension
import dev.nucleusframework.desktop.application.dsl.LaunchAgentDefinition
import dev.nucleusframework.desktop.application.dsl.LaunchAgentSettings
import dev.nucleusframework.desktop.application.tasks.AbstractGenerateMacLaunchAgentsTask
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentOS
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** `macOS { launchAgents { } }`: the plists, and their place in the GraalVM pipeline, which used to drop them. */
class MacLaunchAgentsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun valuesAreEscaped() {
        val agent =
            LaunchAgentDefinition("com.example.a&b").apply {
                bundleProgram("Contents/MacOS/Tom & <Jerry>")
                arguments("--url=https://example.com/?a=1&b=2", "<x>", "&amp;")
                processType("A&B")
            }

        LaunchAgentPlistGenerator.generate(agent, tmp.root, "unused")

        assertEquals(
            listOf(
                "com.example.a&b",
                "Contents/MacOS/Tom & <Jerry>",
                "Contents/MacOS/Tom & <Jerry>",
                "--url=https://example.com/?a=1&b=2",
                "<x>",
                "&amp;",
                "A&B",
            ),
            strings(tmp.root.resolve("com.example.a&b.plist")),
        )
    }

    @Test
    fun graalvmTaskWritesEveryAgentAndDefaultsToTheExecutable() {
        val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
        val settings =
            LaunchAgentSettings().apply {
                agent("com.example.default") { it.arguments("--sync") }
                agent("com.example.script") { it.bundleProgram("Contents/Resources/agent.sh") }
            }
        val dir = tmp.root.resolve("Demo.app/Contents/Library/LaunchAgents")
        val task =
            project.tasks.register("agents", AbstractGenerateMacLaunchAgentsTask::class.java).get().apply {
                agents.set(settings.agents)
                executableName.set("demo-image")
                destinationDir.set(dir)
            }

        task.generate()

        assertEquals(
            listOf("com.example.default", "Contents/MacOS/demo-image", "Contents/MacOS/demo-image", "--sync"),
            strings(dir.resolve("com.example.default.plist")).dropLast(1),
        )
        assertTrue("Contents/Resources/agent.sh" in strings(dir.resolve("com.example.script.plist")))
    }

    @Test
    fun graalvmBundleIsSignedAfterTheAgentsAreWritten() {
        assumeTrue(currentOS == OS.MacOS)
        val project = graalvmProject(withAgent = true)

        val write = project.tasks.getByName(WRITE_TASK) as AbstractGenerateMacLaunchAgentsTask

        assertTrue(WRITE_TASK in dependencies(project.tasks.getByName("codesignGraalvmBundle")))
        assertTrue("cleanGraalvmAppBundle" in dependencies(write))
        assertEquals("demo-image", write.executableName.get())
        assertTrue(
            write.destinationDir
                .get()
                .asFile.invariantSeparatorsPath
                .endsWith(".app/Contents/Library/LaunchAgents"),
        )
    }

    @Test
    fun graalvmBundleWithoutAgentsHasNoExtraTask() {
        assertFalse(WRITE_TASK in graalvmProject(withAgent = false).tasks.names)
    }

    private fun dependencies(task: Task): Set<String> =
        task.taskDependencies
            .getDependencies(task)
            .map { it.name }
            .toSet()

    private fun strings(plist: File): List<String> {
        val factory = DocumentBuilderFactory.newInstance()
        // The DOCTYPE names Apple's DTD: do not fetch it.
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        val nodes = factory.newDocumentBuilder().parse(plist).getElementsByTagName("string")
        return (0 until nodes.length).map { (nodes.item(it) as Element).textContent }
    }

    private fun graalvmProject(withAgent: Boolean): Project {
        val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
        project.plugins.apply("org.jetbrains.kotlin.jvm")
        project.plugins.apply("dev.nucleusframework")
        project.extensions.getByType(NucleusExtension::class.java).application {
            it.mainClass = "demo.MainKt"
            it.graalvm.isEnabled.set(true)
            it.graalvm.imageName.set("demo-image")
            it.nativeDistributions { dist ->
                dist.packageName = "Demo"
                if (withAgent) {
                    dist.macOS { mac -> mac.launchAgents { agents -> agents.agent("com.example.sync") { } } }
                }
            }
        }
        (project as ProjectInternal).evaluate()
        return project
    }

    private companion object {
        const val WRITE_TASK = "generateGraalvmLaunchAgents"
    }
}
