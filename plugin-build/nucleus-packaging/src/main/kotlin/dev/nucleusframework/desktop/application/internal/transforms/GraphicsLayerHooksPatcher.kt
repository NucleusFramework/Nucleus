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
 * ASM bytecode patcher for the `ui-graphics` half of partial redraw: instruments
 * `GraphicsLayer.record` and `GraphicsLayer.draw` to report lifecycle callbacks
 * through `androidx.compose.ui.graphics.layer.NucleusGraphicsLayerHooks`.
 */
public object GraphicsLayerHooksPatcher {
    private const val GRAPHICS_LAYER = "androidx/compose/ui/graphics/layer/GraphicsLayer"
    private const val GRAPHICS_LAYER_ENTRY = "$GRAPHICS_LAYER.class"
    private const val HOOKS = "androidx/compose/ui/graphics/layer/NucleusGraphicsLayerHooks"
    private const val HOOKS_ENTRY = "$HOOKS.class"
    private const val RECORD_PREFIX = "record"
    private const val RECORD_DESC_SUFFIX = "Lkotlin/jvm/functions/Function1;)V"
    private const val DRAW = "draw\$org_jetbrains_compose_ui_ui_graphics"
    private const val DRAW_DESC = "(Landroidx/compose/ui/graphics/Canvas;L$GRAPHICS_LAYER;)V"
    private const val CONSUMER = "java/util/function/Consumer"
    private const val BI_CONSUMER = "java/util/function/BiConsumer"

    /** Whether [jar] holds an unpatched `GraphicsLayer`. */
    public fun hasGraphicsLayerClass(jar: File): Boolean =
        JarFile(jar).use { it.getJarEntry(GRAPHICS_LAYER_ENTRY) != null && it.getJarEntry(HOOKS_ENTRY) == null }

    /**
     * Rewrites [input] into [output]. Returns `false` — with [output] an
     * unmodified copy — when `record` or `draw` cannot be found.
     */
    public fun patchJar(
        input: File,
        output: File,
    ): Boolean {
        val patched =
            JarFile(input).use { jar ->
                val entry = jar.getJarEntry(GRAPHICS_LAYER_ENTRY) ?: return@use null
                patchGraphicsLayer(jar.getInputStream(entry).use { it.readBytes() })
            }
        JarFile(input).use { jar ->
            JarOutputStream(output.outputStream().buffered()).use { out ->
                for (entry in jar.entries()) {
                    val bytes = jar.getInputStream(entry).use { it.readBytes() }
                    out.putNextEntry(ZipEntry(entry.name))
                    out.write(if (entry.name == GRAPHICS_LAYER_ENTRY && patched != null) patched else bytes)
                    out.closeEntry()
                }
                if (patched != null) {
                    out.putNextEntry(ZipEntry(HOOKS_ENTRY))
                    out.write(generateHooks())
                    out.closeEntry()
                }
            }
        }
        return patched != null
    }

    /**
     * `record...(Density, LayoutDirection, IntSize, block)` calls `onRecordStart(this)`
     * first and `onRecordEnd(this)` before returning; `draw$org_jetbrains_compose_ui_ui_graphics`
     * calls `onDraw(this, parentLayer)` first. Returns null when either method is missing.
     */
    public fun patchGraphicsLayer(classBytes: ByteArray): ByteArray? {
        val reader = ClassReader(classBytes)
        val writer = ClassWriter(reader, 0)
        var record = false
        var draw = false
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
                    val instance = access and Opcodes.ACC_STATIC == 0
                    return when {
                        instance && access and Opcodes.ACC_PUBLIC != 0 && name.startsWith(RECORD_PREFIX) &&
                            descriptor.endsWith(RECORD_DESC_SUFFIX) -> {
                            record = true
                            RecordHooks(mv)
                        }
                        instance && name == DRAW && descriptor == DRAW_DESC -> {
                            draw = true
                            DrawHook(mv)
                        }
                        else -> mv
                    }
                }
            }
        reader.accept(visitor, 0)
        return if (record && draw) writer.toByteArray() else null
    }

    private class RecordHooks(
        mv: MethodVisitor,
    ) : MethodVisitor(Opcodes.ASM9, mv) {
        override fun visitCode() {
            super.visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "onRecordStart", "(Ljava/lang/Object;)V", false)
        }

        override fun visitInsn(opcode: Int) {
            if (opcode == Opcodes.RETURN) {
                super.visitVarInsn(Opcodes.ALOAD, 0)
                super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "onRecordEnd", "(Ljava/lang/Object;)V", false)
            }
            super.visitInsn(opcode)
        }

        override fun visitMaxs(
            maxStack: Int,
            maxLocals: Int,
        ) {
            super.visitMaxs(maxOf(maxStack, 1), maxLocals)
        }
    }

    private class DrawHook(
        mv: MethodVisitor,
    ) : MethodVisitor(Opcodes.ASM9, mv) {
        override fun visitCode() {
            super.visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitVarInsn(Opcodes.ALOAD, 2)
            visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "onDraw", "(Ljava/lang/Object;Ljava/lang/Object;)V", false)
        }

        override fun visitMaxs(
            maxStack: Int,
            maxLocals: Int,
        ) {
            super.visitMaxs(maxOf(maxStack, 2), maxLocals)
        }
    }

    private fun generateHooks(): ByteArray {
        val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
        cw.visit(
            Opcodes.V1_8,
            Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL or Opcodes.ACC_SUPER,
            HOOKS,
            null,
            "java/lang/Object",
            null,
        )
        val fieldAccess = Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_VOLATILE
        cw.visitField(fieldAccess, "recordStart", "L$CONSUMER;", null, null).visitEnd()
        cw.visitField(fieldAccess, "recordEnd", "L$CONSUMER;", null, null).visitEnd()
        cw.visitField(fieldAccess, "draw", "L$BI_CONSUMER;", null, null).visitEnd()
        cw.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "()V", null, null).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(Opcodes.RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        generateRelay(cw, "onRecordStart", "recordStart", arity = 1)
        generateRelay(cw, "onRecordEnd", "recordEnd", arity = 1)
        generateRelay(cw, "onDraw", "draw", arity = 2)
        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun generateRelay(
        cw: ClassWriter,
        method: String,
        field: String,
        arity: Int,
    ) {
        val type = if (arity == 1) CONSUMER else BI_CONSUMER
        val args = "Ljava/lang/Object;".repeat(arity)
        cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, method, "($args)V", null, null).apply {
            val none = Label()
            visitCode()
            visitFieldInsn(Opcodes.GETSTATIC, HOOKS, field, "L$type;")
            visitVarInsn(Opcodes.ASTORE, arity)
            visitVarInsn(Opcodes.ALOAD, arity)
            visitJumpInsn(Opcodes.IFNULL, none)
            visitVarInsn(Opcodes.ALOAD, arity)
            for (i in 0 until arity) visitVarInsn(Opcodes.ALOAD, i)
            visitMethodInsn(Opcodes.INVOKEINTERFACE, type, "accept", "($args)V", true)
            visitLabel(none)
            visitInsn(Opcodes.RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
    }
}
