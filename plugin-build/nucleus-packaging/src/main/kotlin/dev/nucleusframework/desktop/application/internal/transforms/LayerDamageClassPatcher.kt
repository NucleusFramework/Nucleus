package dev.nucleusframework.desktop.application.internal.transforms

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry

/**
 * ASM bytecode patcher that adds a `nucleus$contentVersion` counter to Compose's
 * `GraphicsLayerOwnerLayer` (bumped on `invalidate()` and `triggerRepaint()`) and
 * generates `androidx.compose.ui.node.NucleusLayerDamage.contentVersion(Object)`.
 */
public object LayerDamageClassPatcher {
    private const val LAYER = "androidx/compose/ui/node/GraphicsLayerOwnerLayer"
    private const val LAYER_ENTRY = "$LAYER.class"
    private const val ACCESS = "androidx/compose/ui/node/NucleusLayerDamage"
    private const val ACCESS_ENTRY = "$ACCESS.class"
    private const val VERSION_FIELD = "nucleus\$contentVersion"
    private const val BUMP_MAX_STACK = 3
    private val BUMPED_METHODS = setOf("invalidate", "triggerRepaint")

    /** Whether [jar] holds an unpatched `GraphicsLayerOwnerLayer`. */
    public fun hasLayerClass(jar: File): Boolean =
        JarFile(jar).use { it.getJarEntry(LAYER_ENTRY) != null && it.getJarEntry(ACCESS_ENTRY) == null }

    /**
     * Rewrites [input] into [output]. Returns `false` — with [output] an
     * unmodified copy — when the layer class or one of the bumped methods is
     * missing, or the jar was already patched.
     */
    public fun patchJar(
        input: File,
        output: File,
    ): Boolean {
        val patchedLayer =
            JarFile(input).use { jar ->
                val entry = jar.getJarEntry(LAYER_ENTRY) ?: return@use null
                if (jar.getJarEntry(ACCESS_ENTRY) != null) return@use null
                patchLayer(jar.getInputStream(entry).use { it.readBytes() })
            }
        JarFile(input).use { jar ->
            JarOutputStream(output.outputStream().buffered()).use { out ->
                for (entry in jar.entries()) {
                    val bytes = jar.getInputStream(entry).use { it.readBytes() }
                    out.putNextEntry(ZipEntry(entry.name))
                    out.write(if (entry.name == LAYER_ENTRY && patchedLayer != null) patchedLayer else bytes)
                    out.closeEntry()
                }
                if (patchedLayer != null) {
                    out.putNextEntry(ZipEntry(ACCESS_ENTRY))
                    out.write(generateAccess())
                    out.closeEntry()
                }
            }
        }
        return patchedLayer != null
    }

    /**
     * Adds the counter and bumps it at the entry of every method in
     * [BUMPED_METHODS]. Returns null when one of them is missing.
     */
    public fun patchLayer(classBytes: ByteArray): ByteArray? {
        val reader = ClassReader(classBytes)
        val writer = ClassWriter(reader, 0)
        val bumped = mutableSetOf<String>()
        val visitor =
            object : ClassVisitor(Opcodes.ASM9, writer) {
                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor {
                    val mv = super.visitMethod(access, name, descriptor, signature, exceptions)
                    if (name !in BUMPED_METHODS || descriptor != "()V" || access and Opcodes.ACC_STATIC != 0) {
                        return mv
                    }
                    bumped += name
                    return object : MethodVisitor(Opcodes.ASM9, mv) {
                        override fun visitCode() {
                            super.visitCode()
                            visitVarInsn(Opcodes.ALOAD, 0)
                            visitInsn(Opcodes.DUP)
                            visitFieldInsn(Opcodes.GETFIELD, LAYER, VERSION_FIELD, "I")
                            visitInsn(Opcodes.ICONST_1)
                            visitInsn(Opcodes.IADD)
                            visitFieldInsn(Opcodes.PUTFIELD, LAYER, VERSION_FIELD, "I")
                        }

                        override fun visitMaxs(
                            maxStack: Int,
                            maxLocals: Int,
                        ) {
                            super.visitMaxs(maxOf(maxStack, BUMP_MAX_STACK), maxLocals)
                        }
                    }
                }

                override fun visitEnd() {
                    cv
                        .visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_SYNTHETIC, VERSION_FIELD, "I", null, null)
                        .visitEnd()
                    super.visitEnd()
                }
            }
        reader.accept(visitor, 0)
        return if (bumped == BUMPED_METHODS) writer.toByteArray() else null
    }

    private fun generateAccess(): ByteArray {
        val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
        cw.visit(
            Opcodes.V1_8,
            Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL or Opcodes.ACC_SUPER,
            ACCESS,
            null,
            "java/lang/Object",
            null,
        )
        cw.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "()V", null, null).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(Opcodes.RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        cw.visitMethod(
            Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
            "contentVersion",
            "(Ljava/lang/Object;)I",
            null,
            null,
        ).apply {
            val notALayer = Label()
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitTypeInsn(Opcodes.INSTANCEOF, LAYER)
            visitJumpInsn(Opcodes.IFEQ, notALayer)
            visitVarInsn(Opcodes.ALOAD, 0)
            visitTypeInsn(Opcodes.CHECKCAST, LAYER)
            visitFieldInsn(Opcodes.GETFIELD, LAYER, VERSION_FIELD, "I")
            visitInsn(Opcodes.IRETURN)
            visitLabel(notALayer)
            visitInsn(Opcodes.ICONST_M1)
            visitInsn(Opcodes.IRETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        cw.visitEnd()
        return cw.toByteArray()
    }
}
