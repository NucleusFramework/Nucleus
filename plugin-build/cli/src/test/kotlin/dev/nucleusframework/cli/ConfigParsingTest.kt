package dev.nucleusframework.cli

import dev.nucleusframework.cli.commands.InitCommand
import dev.nucleusframework.cli.config.CliOverrides
import dev.nucleusframework.cli.config.ConfigLoader
import dev.nucleusframework.cli.config.JsonSchemaGenerator
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ConfigParsingTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parsesTomlWithEnvInterpolationAndNestedTables() {
        val toml =
            """
            [build]
            command = "mvn -q package"
            classpathDir = "target/lib"

            [application]
            mainClass = "com.example.AppKt"
            nucleusOptimization = true
            jvmArgs = ["-Xmx512m", "-Dfoo=bar"]

            [application.optimization]
            singleJar = false

            [application.nativeDistributions]
            packageName = "demo-app"
            packageVersion = "${'$'}{env.APP_VER:-2.3.4}"
            targetFormats = ["deb", "tar.gz", "AppImage"]

            [application.nativeDistributions.linux]
            debMaintainer = "team@example.com"

            [[application.nativeDistributions.linux.polkitActions]]
            id = "com.example.demo.helper"
            message = "Authenticate to run helper"
            allowActive = "auth_admin"
            """.trimIndent()

        val cfg = ConfigLoader.parseString(toml, "toml", env = mapOf("APP_VER" to "3.1.0"))
        assertEquals("mvn -q package", cfg.build.command)
        assertEquals("target/lib", cfg.build.classpathDir)
        assertEquals("com.example.AppKt", cfg.application.mainClass)
        assertEquals("3.1.0", cfg.application.nativeDistributions.packageVersion)
        assertEquals(
            listOf(TargetFormat.Deb, TargetFormat.Tar, TargetFormat.AppImage),
            cfg.application.nativeDistributions.targetFormats,
        )
        assertEquals(1, cfg.application.nativeDistributions.linux.polkitActions.size)
        assertEquals("com.example.demo.helper", cfg.application.nativeDistributions.linux.polkitActions.first().id)

        val opt = ConfigLoader.resolveOptimizations(cfg.application)
        assertTrue(opt.serialGc)
        assertTrue(opt.compactHeap)
        assertFalse(opt.singleJar)
    }

    @Test
    fun parsesYamlAndDefaultEnvFallback() {
        val yaml =
            """
            build:
              uberJar: bazel-bin/app_deploy.jar
            application:
              mainClass: org.acme.Main
              nativeDistributions:
                packageName: acme
                packageVersion: "${'$'}{env.UNSET_VERSION:-1.2.3}"
                targetFormats:
                  - dmg
                  - nsis
                macOS:
                  bundleID: org.acme.app
            """.trimIndent()

        val cfg = ConfigLoader.parseString(yaml, "yaml", env = emptyMap())
        assertEquals("bazel-bin/app_deploy.jar", cfg.build.uberJar)
        assertEquals("1.2.3", cfg.application.nativeDistributions.packageVersion)
        assertEquals("org.acme.app", cfg.application.nativeDistributions.macOS.bundleID)
        assertEquals(listOf(TargetFormat.Dmg, TargetFormat.Nsis), cfg.application.nativeDistributions.targetFormats)
    }

    @Test
    fun parsesJsonAndAppliesCliOverrides() {
        val dir = tempFolder.newFolder("json-proj")
        File(dir, "nucleus.json").writeText(
            """
            {
              "build": { "classpathDir": "libs" },
              "application": {
                "mainClass": "com.example.OldMain",
                "nativeDistributions": {
                  "packageName": "orig",
                  "packageVersion": "1.0.0",
                  "targetFormats": ["deb"]
                }
              }
            }
            """.trimIndent(),
        )

        val loaded =
            ConfigLoader.load(
                explicitPath = null,
                workingDir = dir,
                overrides =
                    CliOverrides(
                        mainClass = "com.example.NewMain",
                        version = "9.9.9",
                        targetFormats = listOf(TargetFormat.Rpm, TargetFormat.Tar),
                    ),
            )
        assertEquals("com.example.NewMain", loaded.config.application.mainClass)
        assertEquals("9.9.9", loaded.config.application.nativeDistributions.packageVersion)
        assertEquals(listOf(TargetFormat.Rpm, TargetFormat.Tar), loaded.config.application.nativeDistributions.targetFormats)
    }

    @Test
    fun generatesValidDraft202012JsonSchema() {
        val schemaText = JsonSchemaGenerator.generate()
        val obj = Json.parseToJsonElement(schemaText).jsonObject
        assertEquals("https://json-schema.org/draft/2020-12/schema", obj["\$schema"]?.jsonPrimitive?.content)
        val props = obj["properties"]!!.jsonObject
        assertTrue(props.containsKey("build"))
        assertTrue(props.containsKey("application"))
    }

    @Test
    fun initCommandDetectsExternalBuildSystems() {
        val mavenDir = tempFolder.newFolder("maven-app").apply { File(this, "pom.xml").writeText("<project/>") }
        assertEquals("Apache Maven", InitCommand.detectBuildSystem(mavenDir).name)

        val ktDir = tempFolder.newFolder("kt-app").apply { File(this, "module.yaml").writeText("product: jvm/app") }
        val ktDetected = InitCommand.detectBuildSystem(ktDir)
        assertEquals("Kotlin Toolchain (Amper)", ktDetected.name)
        assertEquals("./kotlin package", ktDetected.buildCommand)
        assertEquals("uberJar", ktDetected.inputField)
        assertTrue(ktDetected.inputValue.endsWith("kt-app-jvm-executable.jar"))

        val legacyAmperDir =
            tempFolder.newFolder("amper-app").apply {
                File(this, "module.yaml").writeText("product: jvm/app")
                File(this, "amper").writeText("#!/bin/sh")
            }
        assertEquals("JetBrains Amper", InitCommand.detectBuildSystem(legacyAmperDir).name)

        val bazelDir = tempFolder.newFolder("bazel-app").apply { File(this, "MODULE.bazel").writeText("module(name='x')") }
        assertEquals("Bazel", InitCommand.detectBuildSystem(bazelDir).name)

        val millDir = tempFolder.newFolder("mill-app").apply { File(this, "build.mill").writeText("") }
        assertEquals("Mill", InitCommand.detectBuildSystem(millDir).name)

        val sbtDir = tempFolder.newFolder("sbt-app").apply { File(this, "build.sbt").writeText("") }
        assertEquals("sbt", InitCommand.detectBuildSystem(sbtDir).name)
    }

    @Test
    fun buildInputResolverUnpacksKotlinToolchainNestedExecutableJar() {
        val projDir = tempFolder.newFolder("kt-boot-unpack")
        val nestedJar = File(projDir, "app-jvm-executable.jar")
        val fakeLibBytes =
            java.io.ByteArrayOutputStream().also { baos ->
                java.util.jar.JarOutputStream(baos).use { libJos ->
                    libJos.putNextEntry(java.util.jar.JarEntry("com/dep/Helper.class"))
                    libJos.write(byteArrayOf(1, 2, 3, 4))
                    libJos.closeEntry()
                }
            }.toByteArray()

        java.util.jar.JarOutputStream(nestedJar.outputStream().buffered()).use { jos ->
            jos.putNextEntry(java.util.jar.JarEntry("META-INF/MANIFEST.MF"))
            jos.write(
                (
                    "Manifest-Version: 1.0\n" +
                        "Main-Class: org.springframework.boot.loader.launch.JarLauncher\n" +
                        "Start-Class: com.example.DesktopAppKt\n"
                ).toByteArray(Charsets.UTF_8),
            )
            jos.closeEntry()
            jos.putNextEntry(java.util.jar.JarEntry("BOOT-INF/classes/com/example/DesktopAppKt.class"))
            jos.write(byteArrayOf(5, 6, 7, 8))
            jos.closeEntry()
            jos.putNextEntry(java.util.jar.JarEntry("BOOT-INF/lib/helper-1.0.jar"))
            jos.write(fakeLibBytes)
            jos.closeEntry()
        }

        assertTrue(dev.nucleusframework.cli.pipeline.NestedBootJarUnpacker.isNestedBootJar(nestedJar))
        assertEquals(
            "com.example.DesktopAppKt",
            dev.nucleusframework.cli.pipeline.BuildInputResolver.readManifestMainClass(nestedJar),
        )

        val unpackDir = File(projDir, "work/boot-unpack")
        val (jars, mainJar, isUber) =
            dev.nucleusframework.cli.pipeline.NestedBootJarUnpacker.unpack(
                nestedJar,
                unpackDir,
                dev.nucleusframework.cli.core.CliLogger(quiet = true),
            )
        assertFalse(isUber)
        assertEquals(2, jars.size)
        assertEquals("app-jvm-executable-classes.jar", mainJar.name)
        assertEquals(
            "com.example.DesktopAppKt",
            dev.nucleusframework.cli.pipeline.BuildInputResolver.readManifestMainClass(mainJar),
        )
        assertTrue(jars.any { it.name == "helper-1.0.jar" })
    }
}
