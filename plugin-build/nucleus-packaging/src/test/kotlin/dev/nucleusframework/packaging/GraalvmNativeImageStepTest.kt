package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.NativeImageOptimization
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.FileOutputStream
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class GraalvmNativeImageStepTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `prepareGraalvmMetadata detects reflection and JNI via static ASM analysis`() {
        val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/example/Reflector", null, "java/lang/Object", null)
        cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_NATIVE, "nativePing", "()V", null, null).visitEnd()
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

        val workDir = tempFolder.newFolder("graal-meta")
        val bundle =
            NucleusPackaging.prepareGraalvmMetadata(
                config =
                    PackagingConfig(
                        graalvm = GraalvmConfig(metadataRepository = GraalvmMetadataRepoConfig(enabled = false)),
                    ),
                request = GraalvmMetadataRequest(jars = listOf(jar), workDir = workDir, targetOs = TargetOs.Linux),
            )
        assertEquals(1, bundle.staticReflectionTypes)
        assertEquals(1, bundle.staticJniTypes)
        val json = workDir.resolve("static-analysis/reachability-metadata.json").readText()
        assertTrue(json.contains("com.example.DynamicTarget"))
        assertTrue(json.contains("com.example.Reflector"))
    }

    @Test
    fun `buildNativeImageArgs downgrades Oracle-only optimization on Community GraalVM`() {
        val dummyDir = tempFolder.newFolder("graal")
        val dummyJar = tempFolder.newFile("app.jar")
        val dummyBin = tempFolder.newFile("native-image")
        val config =
            PackagingConfig(
                mainClass = "com.example.MainKt",
                graalvm = GraalvmConfig(optimization = NativeImageOptimization.LEVEL_3, headless = true),
            )
        val req =
            GraalvmNativeImageRequest(
                uberJar = dummyJar,
                allJars = listOf(dummyJar),
                toolchain = GraalvmToolchainInfo(home = dummyDir, nativeImage = dummyBin, isOracle = false),
                outputDir = dummyDir,
                fallbackImageName = "demo",
                targetOs = TargetOs.Linux,
                targetArch = TargetArch.X64,
            )
        val args =
            GraalvmNativeImageStep.buildNativeImageArgs(
                config = config,
                request = req,
                outputBinary = dummyDir.resolve("demo"),
                metadata = GraalvmMetadataBundle(emptyList(), 0, 0, 0, 0, 0, 0),
                logger = NoopNucleusLogger,
            )
        assertTrue(args.contains("-O2"))
        assertTrue(args.contains("-Djava.awt.headless=true"))
        assertTrue(args.contains("-Dnucleus.graalvm.headless=true"))
        assertTrue(args.contains("--enable-native-access=ALL-UNNAMED"))
    }

    @Test
    fun `buildGraalvmNativeImageArgs handles extraClasspath, macOS linker options, and Windows argfile`() {
        val dummyDir = tempFolder.newFolder("graal-args")
        val uberJar = tempFolder.newFile("uber.jar")
        val extraJar = tempFolder.newFile("metadata.jar")
        val stubObj = tempFolder.newFile("cursor_stub.o")
        val resFile = tempFolder.newFile("icon.res")
        val cfgDir = tempFolder.newFolder("cfg-dir")

        val config =
            PackagingConfig(
                mainClass = "com.example.AppKt",
                graalvm =
                    GraalvmConfig(
                        optimization = NativeImageOptimization.LEVEL_1,
                        macOS = GraalvmMacOSConfig(minimumSystemVersion = "13.5"),
                        buildArgs = listOf("-H:+ReportExceptionStackTraces"),
                    ),
            )
        val macArgs =
            NucleusPackaging.buildGraalvmNativeImageArgs(
                config = config,
                request =
                    GraalvmCompileArgsRequest(
                        uberJar = uberJar,
                        outputBinary = dummyDir.resolve("MyApp"),
                        graalvmHome = dummyDir,
                        configDirs = listOf(cfgDir),
                        extraClasspath = extraJar,
                        macOsStubObjFile = stubObj,
                        extraArgs = listOf("-R:-EnableSignalHandling"),
                        includeNoFallback = false,
                        targetOs = TargetOs.MacOS,
                        targetArch = TargetArch.Arm64,
                    ),
            )
        assertTrue(macArgs.contains("-cp"))
        assertTrue(macArgs.contains(extraJar.absolutePath))
        assertTrue(macArgs.contains("-march=native"))
        assertTrue(!macArgs.contains("--no-fallback"))
        assertTrue(macArgs.contains("-H:NativeLinkerOption=-mmacosx-version-min=13.5"))
        assertTrue(macArgs.contains("-H:NativeLinkerOption=${stubObj.absolutePath}"))
        assertTrue(macArgs.contains("-H:ConfigurationFileDirectories=${cfgDir.absolutePath}"))
        assertTrue(macArgs.contains("-R:-EnableSignalHandling"))
        assertTrue(macArgs.contains("-H:+ReportExceptionStackTraces"))

        val winArgs =
            NucleusPackaging.buildGraalvmNativeImageArgs(
                config = config,
                request =
                    GraalvmCompileArgsRequest(
                        uberJar = uberJar,
                        outputBinary = dummyDir.resolve("MyApp"),
                        graalvmHome = dummyDir,
                        configDirs = listOf(cfgDir),
                        windowsResFile = resFile,
                        targetOs = TargetOs.Windows,
                        targetArch = TargetArch.X64,
                    ),
            )
        assertTrue(winArgs.contains("-H:NativeLinkerOption=${resFile.absolutePath}"))
        assertTrue(winArgs.contains("-H:NativeLinkerOption=/SUBSYSTEM:WINDOWS"))
        assertTrue(winArgs.contains("-H:NativeLinkerOption=/ENTRY:mainCRTStartup"))

        val argFile = tempFolder.newFile("native-image.args")
        val cmdArgs = NucleusPackaging.formatGraalvmNativeImageCommandArgs(winArgs, argFile, TargetOs.Windows)
        assertEquals(listOf("@${argFile.absolutePath}"), cmdArgs)
        assertTrue(argFile.readText().contains("-jar"))
    }

    @Test
    fun `cleanupGraalvmMetadata strips noise and respects removeUnresolvable, dryRun, and exactPackages`() {
        val classes = tempFolder.newFolder("app-classes")
        classes.resolve("acme/app/RealClass.class").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(0xCA.toByte(), 0xFE.toByte()))
        }
        val configDir = tempFolder.newFolder("manual-cfg")
        val metadataFile = configDir.resolve("reachability-metadata.json")
        metadataFile.writeText(
            """
            {
              "reflection": [
                { "type": "acme.app.RealClass" },
                { "type": "kotlin.Any" },
                { "type": "acme.app.MissingProbe" },
                { "type": "other.pkg.StaleProbe" }
              ]
            }
            """.trimIndent(),
        )

        val dryResult =
            NucleusPackaging.cleanupGraalvmMetadata(
                GraalvmMetadataCleanupRequest(
                    runtimeClasspath = listOf(classes),
                    targetOs = TargetOs.Linux,
                    configDir = configDir,
                    removeUnresolvable = true,
                    dryRun = true,
                    exactReachabilityPackages = listOf("acme.app"),
                ),
            )
        assertEquals(1, dryResult.agentNoiseRemoved)
        assertEquals(1, dryResult.unresolvableRemoved)
        assertEquals(1, dryResult.unresolvableExactProtected)
        assertEquals(1, dryResult.keptResolvable)
        assertTrue(metadataFile.readText().contains("kotlin.Any"))

        val liveResult =
            NucleusPackaging.cleanupGraalvmMetadata(
                GraalvmMetadataCleanupRequest(
                    runtimeClasspath = listOf(classes),
                    targetOs = TargetOs.Linux,
                    configDir = configDir,
                    removeUnresolvable = true,
                    dryRun = false,
                    exactReachabilityPackages = listOf("acme.app"),
                ),
            )
        assertEquals(2, liveResult.totalRemoved)
        val after = metadataFile.readText()
        assertTrue(after.contains("acme.app.RealClass"))
        assertTrue(after.contains("acme.app.MissingProbe"))
        assertTrue(!after.contains("kotlin.Any"))
        assertTrue(!after.contains("other.pkg.StaleProbe"))
    }

    @Test
    fun `resolveGraalvmMetadataRepository honors excludedModules and moduleToConfigVersion`() {
        val cacheJar1 =
            tempFolder.newFolder("caches", "modules-2", "files-2.1", "com.acme", "alpha", "1.0.0", "abc")
                .resolve("alpha-1.0.0.jar").apply { writeText("jar1") }
        val cacheJar2 =
            tempFolder.newFolder("caches", "modules-2", "files-2.1", "com.acme", "beta", "2.0.0", "def")
                .resolve("beta-2.0.0.jar").apply { writeText("jar2") }
        val zip = tempFolder.newFile("oracle-repo.zip")
        java.util.zip.ZipOutputStream(FileOutputStream(zip)).use { zos ->
            fun addEntry(path: String, content: String) {
                zos.putNextEntry(java.util.zip.ZipEntry(path))
                zos.write(content.toByteArray())
                zos.closeEntry()
            }
            addEntry(
                "com.acme/alpha/index.json",
                """[{"module":"com.acme:alpha","metadata-version":"1.0.0","tested-versions":["1.0.0"]}]""",
            )
            addEntry("com.acme/alpha/1.0.0/reflect-config.json", "[]")
            addEntry(
                "com.acme/beta/index.json",
                """[
                    {"module":"com.acme:beta","metadata-version":"default-dir","latest":true,"tested-versions":["2.0.0"]},
                    {"module":"com.acme:beta","metadata-version":"override-dir","tested-versions":["9.9.9"]}
                ]""".trimIndent(),
            )
            addEntry("com.acme/beta/default-dir/reflect-config.json", "[]")
            addEntry("com.acme/beta/override-dir/reflect-config.json", "[]")
        }

        val outDir = tempFolder.newFolder("l2-out")
        val dirsFile = tempFolder.newFile("repo-dirs.txt")
        val resolved =
            NucleusPackaging.resolveGraalvmMetadataRepository(
                config =
                    PackagingConfig(
                        graalvm =
                            GraalvmConfig(
                                metadataRepository =
                                    GraalvmMetadataRepoConfig(
                                        enabled = true,
                                        version = "0.3.34",
                                        excludedModules = setOf("com.acme:alpha"),
                                        moduleToConfigVersion = mapOf("com.acme:beta" to "9.9.9"),
                                    ),
                            ),
                    ),
                jars = listOf(cacheJar1, cacheJar2),
                zipFile = zip,
                outputDir = outDir,
                outputDirsFile = dirsFile,
            )
        assertEquals(1, resolved.size)
        assertTrue(resolved.single().invariantSeparatorsPath.endsWith("com.acme/beta/override-dir"))
        assertEquals(resolved.single().absolutePath, dirsFile.readText().trim())
    }
}
