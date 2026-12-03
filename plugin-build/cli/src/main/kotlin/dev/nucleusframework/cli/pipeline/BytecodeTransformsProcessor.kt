package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.core.CliLogger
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
 * Applies Nucleus's build-time Compose Desktop bytecode transforms to resolved runtime JARs:
 * 1. `LcdTextDefault`: patches `FontRasterizationSettings.Companion.getPlatformDefault()` in
 *    `ui-text-desktop-*.jar` for Windows ClearType text unless `nucleus.text.lcd.patch=false`.
 * 2. `LayerDamage` (`optimization.partialRedraw`): adds a `nucleus$contentVersion` counter to
 *    `GraphicsLayerOwnerLayer` in `ui-desktop-*.jar` and hooks `GraphicsLayer.record/draw` in
 *    `ui-graphics-desktop-*.jar`.
 */
internal object BytecodeTransformsProcessor {
    private const val UI_TEXT_PREFIX = "ui-text-desktop"
    private const val UI_DESKTOP_PREFIX = "ui-desktop-"
    private const val UI_GRAPHICS_PREFIX = "ui-graphics-desktop-"

    /** Transforms applicable JARs into [outputDir] and returns the updated JAR list. */
    fun process(
        jars: List<File>,
        outputDir: File,
        enableLcdText: Boolean,
        enablePartialRedraw: Boolean,
        logger: CliLogger,
    ): List<File> {
        if (!enableLcdText && !enablePartialRedraw) return jars
        outputDir.mkdirs()

        return jars.map { jar ->
            if (!jar.isFile || !jar.extension.equals("jar", ignoreCase = true)) return@map jar
            when {
                enableLcdText && jar.name.startsWith(UI_TEXT_PREFIX) && LcdTextPatcher.hasTarget(jar) -> {
                    val out = outputDir.resolve("${jar.nameWithoutExtension}-nucleus-lcd.jar")
                    LcdTextPatcher.patchJar(jar, out)
                    logger.debug("Patched Compose LCD text default in ${jar.name}")
                    out
                }
                enablePartialRedraw && jar.name.startsWith(UI_DESKTOP_PREFIX) && LayerDamagePatcher.hasTarget(jar) -> {
                    val out = outputDir.resolve("${jar.nameWithoutExtension}-nucleus-damage.jar")
                    if (LayerDamagePatcher.patchJar(jar, out)) {
                        logger.debug("Patched Compose LayerDamage counter in ${jar.name}")
                        out
                    } else {
                        logger.warn("Nucleus partialRedraw: ${jar.name} does not match expected Compose layer methods")
                        jar
                    }
                }
                enablePartialRedraw &&
                    jar.name.startsWith(UI_GRAPHICS_PREFIX) &&
                    GraphicsLayerHooksPatcher.hasTarget(jar) -> {
                    val out = outputDir.resolve("${jar.nameWithoutExtension}-nucleus-damage.jar")
                    if (GraphicsLayerHooksPatcher.patchJar(jar, out)) {
                        logger.debug("Patched Compose GraphicsLayer hooks in ${jar.name}")
                        out
                    } else {
                        logger.warn("Nucleus partialRedraw: ${jar.name} does not match expected GraphicsLayer methods")
                        jar
                    }
                }
                else -> jar
            }
        }
    }
}

private object LcdTextPatcher {
    private const val FRS = "androidx/compose/ui/text/FontRasterizationSettings"
    private const val COMPANION = "$FRS\$Companion"
    private const val COMPANION_ENTRY = "$COMPANION.class"
    private const val GETTER = "getPlatformDefault"
    private const val ORIGINAL = "nucleus\$originalPlatformDefault"
    private const val GETTER_DESC = "()L$FRS;"
    private const val CACHE_FIELD = "nucleus\$lcdDefault"
    private const val CACHE_FIELD_DESC = "L$FRS;"
    private const val FONT_SMOOTHING = "androidx/compose/ui/text/FontSmoothing"
    private const val FONT_HINTING = "androidx/compose/ui/text/FontHinting"
    private const val CTOR_DESC = "(L$FONT_SMOOTHING;L$FONT_HINTING;ZZ)V"
    private const val OPT_OUT_PROPERTY = "nucleus.text.lcd"

    fun hasTarget(jar: File): Boolean =
        JarFile(jar).use { it.getJarEntry(COMPANION_ENTRY) != null }

    fun patchJar(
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
        check(patched && ctorPresent && smoothingPresent && hintingPresent) {
            "Nucleus LCD text patch: expected Compose ui-text members not found in ${input.name}"
        }
    }

    private fun patchCompanion(classBytes: ByteArray): ByteArray {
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
        check(renamed) { "Method $GETTER$GETTER_DESC not found in $COMPANION" }
        return writer.toByteArray()
    }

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
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "startsWith", "(Ljava/lang/String;)Z", false)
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
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals", "(Ljava/lang/Object;)Z", false)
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
}

private object LayerDamagePatcher {
    private const val LAYER = "androidx/compose/ui/node/GraphicsLayerOwnerLayer"
    private const val LAYER_ENTRY = "$LAYER.class"
    private const val ACCESS = "androidx/compose/ui/node/NucleusLayerDamage"
    private const val ACCESS_ENTRY = "$ACCESS.class"
    private const val VERSION_FIELD = "nucleus\$contentVersion"
    private const val BUMP_MAX_STACK = 3
    private val BUMPED_METHODS = setOf("invalidate", "triggerRepaint")

    fun hasTarget(jar: File): Boolean =
        JarFile(jar).use { it.getJarEntry(LAYER_ENTRY) != null && it.getJarEntry(ACCESS_ENTRY) == null }

    fun patchJar(
        input: File,
        output: File,
    ): Boolean {
        val patched =
            JarFile(input).use { jar ->
                val entry = jar.getJarEntry(LAYER_ENTRY) ?: return@use null
                patchLayer(jar.getInputStream(entry).use { it.readBytes() })
            } ?: return false

        JarFile(input).use { jar ->
            JarOutputStream(output.outputStream().buffered()).use { out ->
                for (entry in jar.entries()) {
                    val bytes = jar.getInputStream(entry).use { it.readBytes() }
                    out.putNextEntry(ZipEntry(entry.name))
                    out.write(if (entry.name == LAYER_ENTRY) patched else bytes)
                    out.closeEntry()
                }
                out.putNextEntry(ZipEntry(ACCESS_ENTRY))
                out.write(generateAccess())
                out.closeEntry()
            }
        }
        return true
    }

    private fun patchLayer(classBytes: ByteArray): ByteArray? {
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
        cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "contentVersion", "(Ljava/lang/Object;)I", null, null)
            .apply {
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

private object GraphicsLayerHooksPatcher {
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

    fun hasTarget(jar: File): Boolean =
        JarFile(jar).use { it.getJarEntry(GRAPHICS_LAYER_ENTRY) != null && it.getJarEntry(HOOKS_ENTRY) == null }

    fun patchJar(
        input: File,
        output: File,
    ): Boolean {
        val patched =
            JarFile(input).use { jar ->
                val entry = jar.getJarEntry(GRAPHICS_LAYER_ENTRY) ?: return@use null
                patchGraphicsLayer(jar.getInputStream(entry).use { it.readBytes() })
            } ?: return false

        JarFile(input).use { jar ->
            JarOutputStream(output.outputStream().buffered()).use { out ->
                for (entry in jar.entries()) {
                    val bytes = jar.getInputStream(entry).use { it.readBytes() }
                    out.putNextEntry(ZipEntry(entry.name))
                    out.write(if (entry.name == GRAPHICS_LAYER_ENTRY) patched else bytes)
                    out.closeEntry()
                }
                out.putNextEntry(ZipEntry(HOOKS_ENTRY))
                out.write(generateHooks())
                out.closeEntry()
            }
        }
        return true
    }

    private fun patchGraphicsLayer(classBytes: ByteArray): ByteArray? {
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
                        instance && access and Opcodes.ACC_PUBLIC != 0 &&
                            name.startsWith(RECORD_PREFIX) && descriptor.endsWith(RECORD_DESC_SUFFIX) -> {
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

    private class RecordHooks(mv: MethodVisitor) : MethodVisitor(Opcodes.ASM9, mv) {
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

    private class DrawHook(mv: MethodVisitor) : MethodVisitor(Opcodes.ASM9, mv) {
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
