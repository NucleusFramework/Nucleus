package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.dsl.JvmApplicationDistributions
import dev.nucleusframework.packaging.ProcessExecutor
import dev.nucleusframework.packaging.ProcessResult
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StripJreFontsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `distributions strip jre fonts by default`() {
        val distributions =
            ProjectBuilder.builder().build().objects.newInstance(JvmApplicationDistributions::class.java)

        assertTrue(distributions.stripJreFonts)
    }

    @Test
    fun `jlink excludes jre fonts unless stripJreFonts is false`() {
        val stripped = jlinkArgs(stripJreFonts = null)
        val kept = jlinkArgs(stripJreFonts = false)

        assertTrue(stripped.contains(JRE_FONTS_EXCLUDE))
        assertFalse(kept.contains(JRE_FONTS_EXCLUDE))
        assertTrue(stripped.contains("--strip-debug"))
        assertTrue(kept.contains("--add-modules"))
    }

    private fun jlinkArgs(stripJreFonts: Boolean?): List<String> {
        val project = ProjectBuilder.builder().build()
        val task =
            project.tasks.register("createRuntimeImage", AbstractJLinkTask::class.java) {
                it.includeAllModules.set(false)
                it.modules.set(listOf("java.base", "java.desktop"))
                it.destinationDir.set(tempFolder.newFolder())
                if (stripJreFonts != null) {
                    it.stripJreFonts.set(stripJreFonts)
                }
            }.get()
        var captured: List<String> = emptyList()
        task.execute(
            ProcessExecutor { command, _, _ ->
                captured = command.drop(1)
                ProcessResult(0, "", "", "")
            },
        )
        return captured
    }

    private companion object {
        const val JRE_FONTS_EXCLUDE = "--exclude-files=glob:/java.desktop/lib/fonts/**"
    }
}
