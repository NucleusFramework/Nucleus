package dev.nucleusframework.desktop.application.internal

import org.gradle.api.logging.Logger
import org.gradle.api.logging.Logging
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LinuxLauncherPackageQueryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val logger: Logger = Logging.getLogger(LinuxLauncherPackageQueryTest::class.java)

    private fun elf(vararg literals: String): ByteArray =
        byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0) +
            literals.joinToString(separator = "\u0000", prefix = "\u0000", postfix = "\u0000").toByteArray()

    @Test
    fun `blanks the rpm and dpkg command literals`() {
        val launcher = elf("rpm", "--queryformat", "%{NAME}", "-qf", "dpkg", "-S", "-ql", "-L")
        val patched = LinuxLauncherPackageQuery.patch(launcher)!!
        val expected = elf("", "pm", "--queryformat", "%{NAME}", "-qf", "", "pkg", "-S", "-ql", "-L")
        // Only the first byte of each literal changes: same size, same offsets.
        assertArrayEquals(expected, patched)
        assertEquals(2, launcher.indices.count { launcher[it] != patched[it] })
    }

    @Test
    fun `leaves words containing the commands alone`() {
        val launcher = elf("rpm", "rpmdb", "dpkg-query", "dpkg", "xrpm")
        val patched = LinuxLauncherPackageQuery.patch(launcher)!!
        assertEquals(2, launcher.indices.count { launcher[it] != patched[it] })
        assertTrue(String(patched).contains("rpmdb\u0000dpkg-query\u0000"))
    }

    @Test
    fun `is a no-op on an already patched launcher`() {
        val once = LinuxLauncherPackageQuery.patch(elf("rpm", "dpkg"))!!
        assertNull(LinuxLauncherPackageQuery.patch(once))
    }

    @Test
    fun `skips a launcher where a literal is missing or repeated`() {
        assertNull(LinuxLauncherPackageQuery.patch(elf("rpm")))
        assertNull(LinuxLauncherPackageQuery.patch(elf("rpm", "dpkg", "dpkg")))
    }

    @Test
    fun `replaces the popen owner queries with false at the same length`() {
        val rpmQuery = "rpm --queryformat '%{NAME}' -qf '%s' 2>/dev/null"
        val dpkgQuery = "dpkg -S '%s' 2>/dev/null"
        val launcher = elf("rpm -ql '%s' 2>/dev/null", "dpkg -L '%s' 2>/dev/null", dpkgQuery, rpmQuery)
        val patched = LinuxLauncherPackageQuery.patch(launcher)!!
        val expected =
            elf(
                "rpm -ql '%s' 2>/dev/null",
                "dpkg -L '%s' 2>/dev/null",
                "false".padEnd(dpkgQuery.length),
                "false".padEnd(rpmQuery.length),
            )
        assertArrayEquals(expected, patched)
        assertNull(LinuxLauncherPackageQuery.patch(patched))
    }

    @Test
    fun `replaces the C++ command prefixes with false at the same length`() {
        val rpmPrefix = "rpm --queryformat '%{NAME}' -qf"
        val launcher = elf(rpmPrefix, "rpm -ql '", "dpkg -L '", "dpkg -S")
        val patched = LinuxLauncherPackageQuery.patch(launcher)!!
        assertArrayEquals(elf("false".padEnd(rpmPrefix.length), "rpm -ql '", "dpkg -L '", "false  "), patched)
        assertNull(LinuxLauncherPackageQuery.patch(patched))
    }

    @Test
    fun `skips files that are not ELF`() {
        assertNull(LinuxLauncherPackageQuery.patch("#!/bin/sh\u0000rpm\u0000dpkg\u0000".toByteArray()))
    }

    @Test
    fun `patches every launcher with a cfg in the app image and keeps it executable`() {
        val dest = tmp.newFolder("app")
        val image = dest.resolve("Demo")
        val bin = image.resolve("bin").apply { mkdirs() }
        val app = image.resolve("lib/app").apply { mkdirs() }
        val main = bin.resolve("Demo").apply { writeBytes(elf("rpm", "dpkg")) }
        val cli = bin.resolve("demo-cli").apply { writeBytes(elf("rpm", "dpkg")) }
        val stray = bin.resolve("helper").apply { writeBytes(elf("rpm", "dpkg")) }
        listOf(main, cli, stray).forEach { it.setExecutable(true) }
        app.resolve("Demo.cfg").writeText("[Application]\n")
        app.resolve("demo-cli.cfg").writeText("[Application]\n")
        val library = image.resolve("lib/libapplauncher.so").apply { writeBytes(elf("rpm", "dpkg")) }

        assertEquals(3, LinuxLauncherPackageQuery.disableInLinuxAppImage(dest, "Demo", logger))
        assertNull(LinuxLauncherPackageQuery.patch(library.readBytes()))
        assertNull(LinuxLauncherPackageQuery.patch(main.readBytes()))
        assertNull(LinuxLauncherPackageQuery.patch(cli.readBytes()))
        assertNotNull(LinuxLauncherPackageQuery.patch(stray.readBytes()))
        assertTrue(main.canExecute() && cli.canExecute())
        assertEquals(0, LinuxLauncherPackageQuery.disableInLinuxAppImage(dest, "Demo", logger))
    }
}
