package dev.nucleusframework.cli

import dev.nucleusframework.cli.config.ConfigLoader
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.desktop.application.internal.ConsumerProguardRules
import dev.nucleusframework.desktop.application.internal.NucleusAppPropertiesWriter
import dev.nucleusframework.desktop.application.internal.SandboxMarkers
import dev.nucleusframework.packaging.AppPropertiesRequest
import dev.nucleusframework.packaging.FlattenJarsRequest
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PackagingServices
import dev.nucleusframework.packaging.SandboxJarsRequest
import dev.nucleusframework.packaging.TargetArch
import dev.nucleusframework.packaging.TargetOs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.io.FileOutputStream
import java.util.Properties
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

class JarProcessorsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val logger = CliLogger(quiet = true)

    @Test
    fun cleanNativeLibsStripsForeignOsAndArchBinaries() {
        val jar = tempFolder.newFile("mixed-natives.jar")
        // Minimal valid ELF x86_64 header (e_machine = 0x003E at offset 18)
        val elfX64 = ByteArray(64).apply {
            this[0] = 0x7F
            this[1] = 'E'.code.toByte()
            this[2] = 'L'.code.toByte()
            this[3] = 'F'.code.toByte()
            this[4] = 2 // 64-bit
            this[5] = 1 // little-endian
            this[18] = 0x3E
            this[19] = 0x00
        }
        // Minimal ELF AArch64 header (e_machine = 0x00B7)
        val elfArm64 = elfX64.copyOf().apply { this[18] = 0xB7.toByte() }
        // Minimal Mach-O 64-bit little-endian header
        val machoArm64 = ByteArray(32).apply {
            this[0] = 0xCF.toByte()
            this[1] = 0xFA.toByte()
            this[2] = 0xED.toByte()
            this[3] = 0xFE.toByte()
            this[4] = 0x0C // CPU_TYPE_ARM64
            this[7] = 0x01
        }
        // Minimal PE DOS + PE\0\0 header
        val peX64 = ByteArray(128).apply {
            this[0] = 'M'.code.toByte()
            this[1] = 'Z'.code.toByte()
            this[0x3C] = 0x40
            this[0x40] = 'P'.code.toByte()
            this[0x41] = 'E'.code.toByte()
            this[0x44] = 0x64.toByte()
            this[0x45] = 0x86.toByte()
        }

        writeJar(
            jar,
            mapOf(
                "native/linux-x64/libfoo.so" to elfX64,
                "native/linux-arm64/libfoo.so" to elfArm64,
                "native/macos-arm64/libfoo.dylib" to machoArm64,
                "native/win-x64/foo.dll" to peX64,
                "com/example/Keep.txt" to "keep".toByteArray(),
            ),
        )

        val outDir = tempFolder.newFolder("cleaned")
        val cleaned =
            NucleusPackaging.cleanNativeLibs(
                jars = listOf(jar),
                outputDir = outDir,
                targetOs = TargetOs.Linux,
                targetArch = TargetArch.X64,
                services = PackagingServices(logger = logger),
            )
        JarFile(cleaned.single()).use { jf ->
            assertNotNull(jf.getJarEntry("native/linux-x64/libfoo.so"))
            assertNotNull(jf.getJarEntry("com/example/Keep.txt"))
            assertNull(jf.getJarEntry("native/linux-arm64/libfoo.so"))
            assertNull(jf.getJarEntry("native/macos-arm64/libfoo.dylib"))
            assertNull(jf.getJarEntry("native/win-x64/foo.dll"))
        }
    }

    @Test
    fun sandboxProcessorExtractsNativesRewritesSystemLoadAndInjectsShim() {
        val classBytes = generateClassCallingSystemLoad("com/example/NativeCaller")
        val jar = tempFolder.newFile("app.jar")
        writeJar(
            jar,
            mapOf(
                "com/example/NativeCaller.class" to classBytes,
                "native/libdemo.so" to byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1),
            ),
        )

        val work = tempFolder.newFolder("sandbox-work")
        val nativesDir = work.resolve("sandbox-natives")
        val result =
            NucleusPackaging.prepareSandboxedJars(
                request =
                    SandboxJarsRequest(
                        jars = listOf(jar),
                        mainJar = jar,
                        outputDir = work.resolve("sandbox-jars"),
                        manifestOutputDir = nativesDir,
                        extractNativesDir = nativesDir,
                    ),
                services = PackagingServices(logger = logger),
            )

        assertTrue(result.manifestFile.isFile)
        val manifest = Properties().apply { result.manifestFile.inputStream().use(::load) }
        assertEquals(2, manifest.size)
        assertTrue(result.rewrittenJars.any { it.name == SandboxMarkers.SHIM_JAR_NAME })

        // Verify System.load call site was rewritten to NucleusSandboxLoader.load
        val rewrittenBytes =
            JarFile(requireNotNull(result.mainJar)).use { jf ->
                val markerText = jf.getInputStream(jf.getJarEntry("native/libdemo.so")).bufferedReader().readText()
                assertTrue(markerText.startsWith("NUCLEUS-SANDBOX-MARKER\n"))
                jf.getInputStream(jf.getJarEntry("com/example/NativeCaller.class")).readBytes()
            }
        var invokedOwner: String? = null
        ClassReader(rewrittenBytes).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor =
                    object : MethodVisitor(Opcodes.ASM9) {
                        override fun visitMethodInsn(
                            opcode: Int,
                            owner: String,
                            mName: String,
                            mDesc: String,
                            isInterface: Boolean,
                        ) {
                            if (mName == "load") invokedOwner = owner
                        }
                    }
            },
            0,
        )
        assertEquals("dev/nucleusframework/sandbox/NucleusSandboxLoader", invokedOwner)
    }

    @Test
    fun proguardConsumerRulesAllowlistsAndExtractsServices() {
        val jarA = tempFolder.newFile("lib-a-1.0.jar")
        writeJar(
            jarA,
            mapOf(
                "META-INF/proguard/safe.pro" to "-keep class com.lib.KeepMe { *; }\n-dontwarn com.lib.**\n".toByteArray(),
                "META-INF/proguard/hostile.pro" to "-keep class com.lib.Bad { *; }\n-obfuscate\n".toByteArray(),
                "META-INF/services/com.lib.Spi" to "# comment\ncom.lib.SpiImpl\n".toByteArray(),
            ),
        )
        val jarB = tempFolder.newFile("excluded-1.0.jar")
        writeJar(
            jarB,
            mapOf("META-INF/proguard/ignored.pro" to "-keep class com.ignored.Foo\n".toByteArray()),
        )

        val outDir = tempFolder.newFolder("consumer-pro")
        val result =
            ConsumerProguardRules.extract(
                jars = listOf(jarA, jarB),
                destinationDir = outDir,
                isExcluded = { jar -> ConsumerProguardRules.isExcluded(jar.name, listOf("excluded*")) },
            )
        val combined = result.files.joinToString("\n") { it.readText() }
        assertTrue(combined.contains("-keep class com.lib.KeepMe"))
        assertTrue(combined.contains("-dontwarn com.lib.**"))
        assertFalse(combined.contains("-obfuscate"))
        assertEquals(1, result.skipped.size)
        assertFalse(combined.contains("com.ignored.Foo"))
        assertTrue(combined.contains("com.lib.SpiImpl"))
    }

    @Test
    fun appPropertiesGeneratorAndJarFlattenerProduceValidArtifacts() {
        val cfg =
            ConfigLoader.parseString(
                """
                [application]
                mainClass = "com.example.MainKt"
                nucleusOptimization = true
                [application.nativeDistributions]
                packageName = "my-app"
                appName = "My App"
                packageVersion = "2.1.0"
                vendor = "Acme"
                """.trimIndent(),
                "toml",
            )
        val dummyJar = tempFolder.newFile("main.jar")
        writeJar(dummyJar, mapOf("META-INF/services/com.example.Svc" to "com.example.ImplA\n".toByteArray()))
        val libJar = tempFolder.newFile("lib.jar")
        writeJar(libJar, mapOf("META-INF/services/com.example.Svc" to "com.example.ImplB\n".toByteArray()))

        val appPropsResult =
            NucleusPackaging.generateAppProperties(
                config = cfg.application,
                request =
                    AppPropertiesRequest(
                        fallbackAppName = "my-app",
                        mainClass = "com.example.MainKt",
                        createMetadataJar = true,
                    ),
                outputDir = tempFolder.newFolder("meta"),
            )
        val metaJar = requireNotNull(appPropsResult.metadataJar)
        val props = Properties()
        JarFile(metaJar).use { jf ->
            jf.getInputStream(jf.getJarEntry(NucleusAppPropertiesWriter.RESOURCE_ENTRY)).use(props::load)
        }
        assertEquals("2.1.0", props["app.version"])
        assertEquals("My App", props["app.name"])
        assertEquals("true", props["optimization.idleGc"])

        val flat = tempFolder.newFile("uber.jar")
        NucleusPackaging.flattenJars(
            request =
                FlattenJarsRequest(
                    jars = listOf(dummyJar, libJar, metaJar),
                    outputJar = flat,
                    mainClass = "com.example.MainKt",
                ),
            services = PackagingServices(logger = logger),
        )
        JarFile(flat).use { jf ->
            assertEquals("com.example.MainKt", jf.manifest.mainAttributes.getValue("Main-Class"))
            val svcLines =
                jf.getInputStream(jf.getJarEntry("META-INF/services/com.example.Svc")).bufferedReader().readLines()
            assertEquals(listOf("com.example.ImplA", "com.example.ImplB"), svcLines)
            assertNotNull(jf.getJarEntry(NucleusAppPropertiesWriter.RESOURCE_ENTRY))
        }
    }

    private fun writeJar(
        target: File,
        entries: Map<String, ByteArray>,
    ) {
        JarOutputStream(FileOutputStream(target)).use { jos ->
            for ((name, bytes) in entries) {
                jos.putNextEntry(JarEntry(name))
                jos.write(bytes)
                jos.closeEntry()
            }
        }
    }

    private fun generateClassCallingSystemLoad(internalName: String): ByteArray {
        val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
        val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "loadIt", "(Ljava/lang/String;)V", null, null)
        mv.visitCode()
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "load", "(Ljava/lang/String;)V", false)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(1, 1)
        mv.visitEnd()
        cw.visitEnd()
        return cw.toByteArray()
    }
}
