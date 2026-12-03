package dev.nucleusframework.cli

import dev.nucleusframework.cli.config.ConfigLoader
import dev.nucleusframework.cli.pipeline.ElectronBuilderConfigContext
import dev.nucleusframework.cli.pipeline.ElectronBuilderConfigGenerator
import dev.nucleusframework.cli.pipeline.FlathubEngine
import dev.nucleusframework.cli.pipeline.graalvm.GraalvmMetadataEngine
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.FlathubChecks
import dev.nucleusframework.desktop.application.internal.FlathubRepository
import dev.nucleusframework.desktop.application.internal.FlathubSource
import dev.nucleusframework.desktop.application.internal.UpdateFeedServer
import dev.nucleusframework.desktop.application.internal.UpdateYmlChecksums
import dev.nucleusframework.desktop.application.internal.UpdateYmlMerger
import dev.nucleusframework.internal.utils.Arch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.FileOutputStream
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class PackagingEnginesTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun electronBuilderConfigGeneratorCoversLinuxMacAndWindows() {
        val cfg =
            ConfigLoader.parseString(
                """
                [application]
                mainClass = "com.example.MainKt"
                [application.nativeDistributions]
                packageName = "demo"
                appName = "Demo App"
                packageVersion = "1.5.0"
                vendor = "Demo Co"
                [[application.nativeDistributions.fileAssociations]]
                mimeType = "application/x-demo"
                extension = "dmo"
                description = "Demo Document"
                [[application.nativeDistributions.urlProtocols]]
                name = "Demo Protocol"
                schemes = ["demo"]
                [application.nativeDistributions.macOS]
                bundleID = "com.example.demo"
                [application.nativeDistributions.windows.nsis]
                oneClick = false
                [application.nativeDistributions.linux]
                debMaintainer = "ops@example.com"
                """.trimIndent(),
                "toml",
            )
        val baseDir = tempFolder.newFolder("eb-cfg")
        val dist = cfg.application.nativeDistributions

        val rpmYaml =
            ElectronBuilderConfigGenerator.generate(
                ElectronBuilderConfigContext(dist, baseDir, TargetFormat.Rpm, Arch.X64, "demo"),
            )
        assertTrue(rpmYaml.contains("--rpm-auto-add-directories"))
        assertTrue(rpmYaml.contains("x-scheme-handler/demo;"))
        assertTrue(rpmYaml.contains("publish: null"))

        val dmgYaml =
            ElectronBuilderConfigGenerator.generate(
                ElectronBuilderConfigContext(dist, baseDir, TargetFormat.Dmg, Arch.Arm64, "demo", macBundleName = "Demo App"),
            )
        assertTrue(dmgYaml.contains("appId: \"com.example.demo\""))
        assertTrue(dmgYaml.contains("productName: \"Demo App\""))

        val nsisYaml =
            ElectronBuilderConfigGenerator.generate(
                ElectronBuilderConfigContext(dist, baseDir, TargetFormat.Nsis, Arch.X64, "demo"),
            )
        assertTrue(nsisYaml.contains("oneClick: false"))
    }

    @Test
    fun updateFeedEngineMergesManifestsUpdatesChecksumsAndParsesRanges() {
        val debYml =
            """
            version: 2.0.0
            files:
              - url: demo-2.0.0-x64.deb
                sha512: HASH_DEB
                size: 1000
            path: demo-2.0.0-x64.deb
            sha512: HASH_DEB
            releaseDate: '2026-01-01T10:00:00.000Z'
            """.trimIndent()
        val appImageYml =
            """
            version: 2.0.0
            files:
              - url: demo-2.0.0-x64.AppImage
                sha512: HASH_APPIMAGE
                size: 2000
            path: demo-2.0.0-x64.AppImage
            sha512: HASH_APPIMAGE
            releaseDate: '2026-01-01T12:00:00.000Z'
            """.trimIndent()

        val merged = UpdateYmlMerger.merge(listOf(debYml, appImageYml))
        assertTrue(merged.contains("demo-2.0.0-x64.AppImage"))
        assertTrue(merged.contains("demo-2.0.0-x64.deb"))
        assertTrue(merged.contains("2026-01-01T12:00:00.000Z"))

        val updated = UpdateYmlChecksums.updateYamlEntry(merged, "demo-2.0.0-x64.deb", "NEW_HASH", 1234)
        assertTrue(updated.contains("sha512: NEW_HASH"))
        assertTrue(updated.contains("size: 1234"))

        assertEquals(0L to 15L, UpdateFeedServer.parseRange("bytes=0-15", 100))
        assertEquals(90L to 99L, UpdateFeedServer.parseRange("bytes=-10", 100))
    }

    @Test
    fun flathubEngineValidatesSpecAndGeneratesMetadata() {
        val cfg =
            ConfigLoader.parseString(
                """
                [application.nativeDistributions]
                packageName = "demo"
                appName = "Demo"
                packageVersion = "1.0.0"
                vendor = "Demo Org"
                description = "A demo desktop app."
                [application.nativeDistributions.linux.flathub]
                enabled = true
                appId = "org.example.Demo"
                summary = "Compact desktop demo"
                projectLicense = "MIT"
                arches = ["x86_64"]
                [[application.nativeDistributions.linux.flathub.screenshots]]
                url = "https://example.org/shot.png"
                caption = "Main window"
                """.trimIndent(),
                "toml",
            )
        val spec = FlathubEngine.resolveSpec(cfg.application.nativeDistributions, "demo")
        assertNotNull(spec)
        assertTrue(FlathubChecks.problems(spec!!).isEmpty())

        val metainfo = FlathubRepository.metainfo(spec)
        assertTrue(metainfo.contains("<id>org.example.Demo</id>"))
        assertTrue(metainfo.contains("<project_license>MIT</project_license>"))

        val manifest =
            FlathubRepository.manifest(
                spec,
                listOf(FlathubSource(spec.arches.first(), "demo-1.0.0.tar.gz", isUrl = false, sha256 = "deadbeef")),
            )
        assertTrue(manifest.contains("id: org.example.Demo"))
        assertTrue(manifest.contains("sha256: deadbeef"))

        val flathubJson = FlathubRepository.flathubJson(spec)
        assertNotNull(flathubJson)
        assertTrue(flathubJson!!.contains("x86_64"))
    }

    @Test
    fun graalvmStaticBytecodeAnalyzerDetectsReflectionAndJni() {
        val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/example/Reflector", null, "java/lang/Object", null)
        // Native method -> JNI registration
        cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_NATIVE, "nativePing", "()V", null, null).visitEnd()
        // Class.forName("com.example.DynamicTarget") -> Reflection registration
        val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "load", "()V", null, null)
        mv.visitCode()
        mv.visitLdcInsn("com.example.DynamicTarget")
        mv.visitMethodInsn(
            Opcodes.INVOKESTATIC,
            "java/lang/Class",
            "forName",
            "(Ljava/lang/String;)Ljava/lang/Class;",
            false,
        )
        mv.visitInsn(Opcodes.POP)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(1, 0)
        mv.visitEnd()
        cw.visitEnd()

        val jar = tempFolder.newFile("reflect.jar")
        JarOutputStream(FileOutputStream(jar)).use { jos ->
            jos.putNextEntry(JarEntry("com/example/Reflector.class"))
            jos.write(cw.toByteArray())
            jos.closeEntry()
        }

        val outDir = tempFolder.newFolder("graal-meta")
        val stats = GraalvmMetadataEngine.analyzeBytecode(listOf(jar), outDir)
        assertEquals(1, stats.reflectionTypes)
        assertEquals(1, stats.jniTypes)
        val json = outDir.resolve("reachability-metadata.json").readText()
        assertTrue(json.contains("com.example.DynamicTarget"))
        assertTrue(json.contains("com.example.Reflector"))
    }
}
