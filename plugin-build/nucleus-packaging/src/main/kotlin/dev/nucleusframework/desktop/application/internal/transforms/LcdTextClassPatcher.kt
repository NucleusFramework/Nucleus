package dev.nucleusframework.desktop.application.internal.transforms

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry

/**
 * ASM bytecode patcher that enables LCD / ClearType text on Windows by rewriting
 * `FontRasterizationSettings.Companion.getPlatformDefault()` in `ui-text-desktop`.
 *
 * The original getter is kept (renamed) and a caching wrapper is generated that, on
 * Windows, returns `SubpixelAntiAlias` settings unless the app opts out with
 * `-Dnucleus.text.lcd=false`; every other OS delegates to the original.
 */
public object LcdTextClassPatcher {
    private const val FRS = "androidx/compose/ui/text/FontRasterizationSettings"
    private const val COMPANION = "$FRS\$Companion"
    private const val COMPANION_ENTRY = "$COMPANION.class"
    private const val GETTER = "getPlatformDefault"
    private const val GETTER_DESC = "()L$FRS;"
    private const val ORIGINAL = "nucleus\$originalPlatformDefault"
    private const val CACHE_FIELD = "nucleus\$lcdDefault"
    private const val CACHE_FIELD_DESC = "L$FRS;"
    private const val FONT_SMOOTHING = "androidx/compose/ui/text/FontSmoothing"
    private const val FONT_HINTING = "androidx/compose/ui/text/FontHinting"
    private const val CTOR_DESC = "(L$FONT_SMOOTHING;L$FONT_HINTING;ZZ)V"
    private const val OPT_OUT_PROPERTY = "nucleus.text.lcd"

    /** Whether [jar] contains `FontRasterizationSettings$Companion`. */
    public fun hasCompanionClass(jar: File): Boolean =
        JarFile(jar).use { it.getJarEntry(COMPANION_ENTRY) != null }

    /**
     * Rewrites [input] into [output], patching the Companion class and verifying every
     * member the generated wrapper references (constructor, enum fields) still exists in
     * the artifact.
     */
    public fun patchJar(
        input: File,
        output: File,
    ) {
        var patched = false
        var ctorPresent = false
        var smoothingPresent = false
        var hintingPresent = false
        JarFile(input).use { jar ->
            JarOutputStream(output.outputStream().buffered()).use { out ->
                for (entry in jar.entries()) {
                    val bytes = jar.getInputStream(entry).use { it.readBytes() }
                    out.putNextEntry(ZipEntry(entry.name))
                    when (entry.name) {
                        COMPANION_ENTRY -> {
                            out.write(patchCompanion(bytes))
                            patched = true
                        }
                        "$FRS.class" -> {
                            ctorPresent = hasMethod(bytes, "<init>", CTOR_DESC)
                            out.write(bytes)
                        }
                        "$FONT_SMOOTHING.class" -> {
                            smoothingPresent = hasField(bytes, "SubpixelAntiAlias")
                            out.write(bytes)
                        }
                        "$FONT_HINTING.class" -> {
                            hintingPresent = hasField(bytes, "Normal")
                            out.write(bytes)
                        }
                        else -> out.write(bytes)
                    }
                    out.closeEntry()
                }
            }
        }
        val missing =
            buildList {
                if (!patched) add(COMPANION_ENTRY)
                if (!ctorPresent) add("FontRasterizationSettings.<init>$CTOR_DESC")
                if (!smoothingPresent) add("FontSmoothing.SubpixelAntiAlias")
                if (!hintingPresent) add("FontHinting.Normal")
            }
        check(missing.isEmpty()) {
            "Nucleus LCD text patch: ${missing.joinToString()} not found in ${input.name}. " +
                "The Compose ui-text layout changed — update LcdTextDefaultTransform " +
                "or disable the patch with -Pnucleus.text.lcd.patch=false."
        }
    }

    private fun hasMethod(
        classBytes: ByteArray,
        name: String,
        descriptor: String,
    ): Boolean {
        var found = false
        ClassReader(classBytes).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitMethod(
                    access: Int,
                    methodName: String,
                    methodDescriptor: String,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor? {
                    if (methodName == name && methodDescriptor == descriptor) found = true
                    return null
                }
            },
            ClassReader.SKIP_CODE,
        )
        return found
    }

    private fun hasField(
        classBytes: ByteArray,
        name: String,
    ): Boolean {
        var found = false
        ClassReader(classBytes).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitField(
                    access: Int,
                    fieldName: String,
                    descriptor: String,
                    signature: String?,
                    value: Any?,
                ): FieldVisitor? {
                    if (fieldName == name) found = true
                    return null
                }
            },
            ClassReader.SKIP_CODE,
        )
        return found
    }

    /** Patches the Companion class bytes; fails loudly if the getter is missing. */
    public fun patchCompanion(classBytes: ByteArray): ByteArray {
        val reader = ClassReader(classBytes)
        val writer =
            object : ClassWriter(reader, COMPUTE_FRAMES) {
                override fun getCommonSuperClass(
                    type1: String,
                    type2: String,
                ): String = if (type1 == type2) type1 else "java/lang/Object"
            }
        var renamed = false
        val visitor =
            object : ClassVisitor(Opcodes.ASM9, writer) {
                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor {
                    if (name == GETTER && descriptor == GETTER_DESC) {
                        renamed = true
                        return super.visitMethod(access, ORIGINAL, descriptor, signature, exceptions)
                    }
                    return super.visitMethod(access, name, descriptor, signature, exceptions)
                }

                override fun visitEnd() {
                    cv
                        .visitField(
                            Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or
                                Opcodes.ACC_VOLATILE or Opcodes.ACC_SYNTHETIC,
                            CACHE_FIELD,
                            CACHE_FIELD_DESC,
                            null,
                            null,
                        ).visitEnd()
                    generateWrapper(cv)
                    super.visitEnd()
                }
            }
        reader.accept(visitor, 0)
        check(renamed) {
            "Nucleus LCD text patch: method $GETTER$GETTER_DESC not found in " +
                "FontRasterizationSettings\$Companion. The Compose ui-text API " +
                "changed — update LcdTextDefaultTransform or disable the patch " +
                "with -Pnucleus.text.lcd.patch=false."
        }
        return writer.toByteArray()
    }

    @Suppress("LongMethod")
    private fun generateWrapper(cv: ClassVisitor) {
        val mv = cv.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, GETTER, GETTER_DESC, null, null)
        val compute = Label()
        val fallback = Label()
        val store = Label()
        mv.visitCode()
        mv.visitFieldInsn(Opcodes.GETSTATIC, COMPANION, CACHE_FIELD, CACHE_FIELD_DESC)
        mv.visitVarInsn(Opcodes.ASTORE, 1)
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitJumpInsn(Opcodes.IFNULL, compute)
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitInsn(Opcodes.ARETURN)
        mv.visitLabel(compute)
        mv.visitLdcInsn("os.name")
        mv.visitLdcInsn("")
        mv.visitMethodInsn(
            Opcodes.INVOKESTATIC,
            "java/lang/System",
            "getProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
            false,
        )
        mv.visitLdcInsn("Windows")
        mv.visitMethodInsn(
            Opcodes.INVOKEVIRTUAL,
            "java/lang/String",
            "startsWith",
            "(Ljava/lang/String;)Z",
            false,
        )
        mv.visitJumpInsn(Opcodes.IFEQ, fallback)
        mv.visitLdcInsn("false")
        mv.visitLdcInsn(OPT_OUT_PROPERTY)
        mv.visitMethodInsn(
            Opcodes.INVOKESTATIC,
            "java/lang/System",
            "getProperty",
            "(Ljava/lang/String;)Ljava/lang/String;",
            false,
        )
        mv.visitMethodInsn(
            Opcodes.INVOKEVIRTUAL,
            "java/lang/String",
            "equals",
            "(Ljava/lang/Object;)Z",
            false,
        )
        mv.visitJumpInsn(Opcodes.IFNE, fallback)
        mv.visitTypeInsn(Opcodes.NEW, FRS)
        mv.visitInsn(Opcodes.DUP)
        mv.visitFieldInsn(Opcodes.GETSTATIC, FONT_SMOOTHING, "SubpixelAntiAlias", "L$FONT_SMOOTHING;")
        mv.visitFieldInsn(Opcodes.GETSTATIC, FONT_HINTING, "Normal", "L$FONT_HINTING;")
        mv.visitInsn(Opcodes.ICONST_1)
        mv.visitInsn(Opcodes.ICONST_0)
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, FRS, "<init>", CTOR_DESC, false)
        mv.visitJumpInsn(Opcodes.GOTO, store)
        mv.visitLabel(fallback)
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, COMPANION, ORIGINAL, GETTER_DESC, false)
        mv.visitLabel(store)
        mv.visitInsn(Opcodes.DUP)
        mv.visitFieldInsn(Opcodes.PUTSTATIC, COMPANION, CACHE_FIELD, CACHE_FIELD_DESC)
        mv.visitInsn(Opcodes.ARETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }
}
