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
        assertTrue(args.contains("--enable-native-access=ALL-UNNAMED"))
    }
}
