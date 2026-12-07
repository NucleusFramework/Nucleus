package dev.nucleusframework.securestorage.e2e

import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

/**
 * A real MSIX package for the Windows package store E2E, registered loose (`Add-AppxPackage
 * -Register`, needs Developer Mode) and removed by [close]. Only a package's own executables get
 * its identity, started through their execution alias: the processes they start do not (measured,
 * `GetCurrentPackageFamilyName` answers `APPMODEL_ERROR_NO_PACKAGE` in them). So the package holds
 * the test JDK itself (hard links to `java.home`) as one application, running [E2eChild] with the
 * test classpath, and a copy of Windows PowerShell as another, for the WinRT oracle.
 */
internal class WindowsTestPackage private constructor(
    val name: String,
    private val directory: File,
    private val javaAlias: File,
    private val powershellAlias: File,
) : AutoCloseable {
    /** The package family name Windows assigned. */
    val familyName: String by lazy { powershell("(Get-AppxPackage '$name').PackageFamilyName").trim() }

    /** Where the package store keeps its files: `%LOCALAPPDATA%\Packages\<family>\LocalState\…`. */
    val storeRoot: File
        get() = File(System.getenv("LOCALAPPDATA"), "Packages\\$familyName\\LocalState\\nucleus-secure-storage")

    /** `ApplicationData.Current.LocalFolder`, read inside the package by WinRT itself. */
    fun localFolder(): String {
        val out = File.createTempFile("local-folder", ".txt", directory)
        val script =
            "\$null = [Windows.Storage.ApplicationData, Windows.Storage, ContentType = WindowsRuntime]; " +
                "[Windows.Storage.ApplicationData]::Current.LocalFolder.Path | Set-Content -Encoding UTF8 '${out.path}'"
        ProcessBuilder(powershellAlias.path, "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", script)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
            .waitFor(60, TimeUnit.SECONDS)
        return out.readText(Charsets.UTF_8).trim().removePrefix("")
    }

    /** Starts [E2eChild] with [args] inside the package; its output goes to a file [PackagedChild] reads. */
    fun start(vararg args: String): PackagedChild {
        val out = File.createTempFile("child", ".out", directory)
        val argFile = File.createTempFile("child", ".args", directory)
        val jvmArgs =
            listOf(
                "-cp",
                System.getProperty("java.class.path"),
                "-Dnucleus.e2e.packageStore=true",
                "-Dnucleus.e2e.out=${out.path}",
                E2eChild::class.java.name,
            ) + args
        // java's @argfile: one quoted argument per line, backslashes escaped.
        argFile.writeText(jvmArgs.joinToString("\n") { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" })
        val process =
            ProcessBuilder(javaAlias.path, "@${argFile.path}")
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        return PackagedChild(process, out)
    }

    /** Runs [E2eChild] with [args] inside the package; its result line. */
    fun run(
        vararg args: String,
        timeoutSeconds: Long = 120,
    ): String = start(*args).result(timeoutSeconds)

    override fun close() {
        powershell("Get-AppxPackage '$name' | Remove-AppxPackage")
    }

    companion object {
        /** Whether this machine can register a loose package (Windows with Developer Mode). */
        fun supported(): Boolean =
            System.getProperty("os.name").startsWith("Windows") &&
                powershell(
                    "(Get-ItemProperty 'HKLM:\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\AppModelUnlock' " +
                        "-ErrorAction SilentlyContinue).AllowDevelopmentWithoutDevLicense",
                ).trim() == "1"

        /** Registers a package named [name] in a fresh directory under [parent]. */
        fun register(
            name: String,
            parent: File,
        ): WindowsTestPackage {
            powershell("Get-AppxPackage '$name' | Remove-AppxPackage")
            val directory = File(parent, name).apply { deleteRecursively() }
            File(directory, "Assets").mkdirs()
            File(System.getenv("SystemRoot"), "System32\\WindowsPowerShell\\v1.0\\powershell.exe")
                .copyTo(File(directory, "powershell.exe"))
            linkTree(File(System.getProperty("java.home")), File(directory, "jdk"))
            for ((file, size) in listOf("Logo.png" to 50, "Square150.png" to 150, "Square44.png" to 44)) {
                ImageIO.write(
                    BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB),
                    "png",
                    File(directory, "Assets\\$file"),
                )
            }
            val alias = name.lowercase().replace('.', '-')
            File(directory, "AppxManifest.xml").writeText(manifest(name, alias))
            val error = powershell("Add-AppxPackage -Register '${File(directory, "AppxManifest.xml").path}'")
            check(error.isBlank()) { "Add-AppxPackage failed: $error" }
            val apps = File(System.getenv("LOCALAPPDATA"), "Microsoft\\WindowsApps")
            return WindowsTestPackage(name, directory, File(apps, "$alias-java.exe"), File(apps, "$alias-ps.exe"))
        }

        /** Runs a Windows PowerShell [command] outside any package; its output, errors included. */
        fun powershell(command: String): String {
            val process =
                ProcessBuilder("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", command)
                    .redirectErrorStream(true)
                    .start()
            val output = process.inputStream.bufferedReader().readText()
            process.waitFor(120, TimeUnit.SECONDS)
            return output
        }

        /**
         * Hard links every file of [source] under [target] (same volume: instant), except the
         * executables, copied: an executable shared by two registered packages through a hard link
         * belongs to the last one registered, and the other's alias then fails with
         * `APPMODEL_ERROR_NO_PACKAGE`.
         */
        private fun linkTree(
            source: File,
            target: File,
        ) {
            source.walkTopDown().forEach { file ->
                val copy = File(target, file.relativeTo(source).path)
                if (file.isDirectory) {
                    copy.mkdirs()
                } else if (file.extension.equals("exe", ignoreCase = true)) {
                    file.copyTo(copy)
                } else {
                    try {
                        Files.createLink(copy.toPath(), file.toPath())
                    } catch (_: IOException) {
                        file.copyTo(copy)
                    }
                }
            }
        }

        private fun manifest(
            name: String,
            alias: String,
        ): String {
            fun application(
                id: String,
                executable: String,
                aliasName: String,
            ) = """
                <Application Id="$id" Executable="$executable" EntryPoint="Windows.FullTrustApplication">
                  <uap:VisualElements DisplayName="$name $id" Description="$name" BackgroundColor="transparent"
                    Square150x150Logo="Assets\Square150.png" Square44x44Logo="Assets\Square44.png"/>
                  <Extensions>
                    <uap5:Extension Category="windows.appExecutionAlias">
                      <uap5:AppExecutionAlias><uap5:ExecutionAlias Alias="$aliasName"/></uap5:AppExecutionAlias>
                    </uap5:Extension>
                  </Extensions>
                </Application>
                """
            return """
                <?xml version="1.0" encoding="utf-8"?>
                <Package xmlns="http://schemas.microsoft.com/appx/manifest/foundation/windows10"
                  xmlns:uap="http://schemas.microsoft.com/appx/manifest/uap/windows10"
                  xmlns:uap5="http://schemas.microsoft.com/appx/manifest/uap/windows10/5"
                  xmlns:rescap="http://schemas.microsoft.com/appx/manifest/foundation/windows10/restrictedcapabilities"
                  IgnorableNamespaces="uap uap5 rescap">
                  <Identity Name="$name" Publisher="CN=Nucleus Secure Storage E2E" Version="1.0.0.0"/>
                  <Properties>
                    <DisplayName>$name</DisplayName>
                    <PublisherDisplayName>Nucleus</PublisherDisplayName>
                    <Logo>Assets\Logo.png</Logo>
                  </Properties>
                  <Dependencies>
                    <TargetDeviceFamily Name="Windows.Desktop" MinVersion="10.0.17763.0" MaxVersionTested="10.0.26100.0"/>
                  </Dependencies>
                  <Resources><Resource Language="en-us"/></Resources>
                  <Applications>
                    ${application("Java", "jdk\\bin\\java.exe", "$alias-java.exe")}
                    ${application("Ps", "powershell.exe", "$alias-ps.exe")}
                  </Applications>
                  <Capabilities><rescap:Capability Name="runFullTrust"/></Capabilities>
                </Package>
                """.trimIndent()
        }
    }
}

/** An [E2eChild] running inside a package, read through its output file. */
internal class PackagedChild(
    val process: Process,
    private val out: File,
) {
    val lines: List<String>
        get() = if (out.exists()) out.readLines(Charsets.UTF_8) else emptyList()

    /** The result line (`OK …` / `ERR …`), or how the child failed. */
    fun result(timeoutSeconds: Long): String {
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return "TIMEOUT after ${timeoutSeconds}s: ${lines.takeLast(5)}"
        }
        return lines.lastOrNull { it.startsWith("OK ") || it.startsWith("ERR ") }
            ?: "NO RESULT (exit ${process.exitValue()}): ${lines.takeLast(5)}"
    }

    /** Waits until a line satisfies [predicate]. */
    fun awaitLine(
        timeoutSeconds: Long,
        predicate: (String) -> Boolean,
    ): String? {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (System.nanoTime() < end) {
            lines.firstOrNull(predicate)?.let { return it }
            Thread.sleep(50)
        }
        return null
    }
}
