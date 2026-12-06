package dev.nucleusframework.desktop.application.internal.transforms

import org.gradle.api.Project
import org.gradle.api.artifacts.transform.CacheableTransform
import org.gradle.api.artifacts.transform.InputArtifact
import org.gradle.api.artifacts.transform.TransformAction
import org.gradle.api.artifacts.transform.TransformOutputs
import org.gradle.api.artifacts.transform.TransformParameters
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Classpath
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
 * Keeps Compose from starting the AWT toolkit behind a Tao app's back.
 *
 * Two Compose code paths created `sun.awt.X11.XToolkit` / `WToolkit` /
 * `LWCToolkit` in an app that never opens an AWT window — an X11 connection
 * even under Wayland, and the `AWT-XAWT`, `AWT-EventQueue`, `TimerQueue`
 * threads:
 *
 * 1. **`postDelayed`** (`androidx.compose.ui.Actuals_skikoKt`, used by
 *    `RectManager`'s `onLayoutRectChanged` throttling on the first layout of
 *    every window) launches on Skiko's `MainUIDispatcher_awtKt
 *    .getMainUIDispatcher()`, a `SwingDispatcher` (`SwingUtilities
 *    .invokeLater`, `javax.swing.Timer`). Besides starting the toolkit, it ran
 *    those callbacks on the AWT event dispatch thread, concurrently with the
 *    Tao main thread that owns the composition. [MainUiDispatcherPatcher]
 *    makes `getMainUIDispatcher()` return a generated dispatcher that
 *    forwards to `Dispatchers.Main` — the Tao main thread under
 *    `window-runtime` — and keeps Skiko's `SwingDispatcher` when no module
 *    provides `Dispatchers.Main` (a plain AWT host: Compose 1.13 no longer
 *    brings `kotlinx-coroutines-swing`).
 * 2. **Wheel scrolls**: foundation's scroll config reads `scrollAmount`,
 *    `scrollType` and `preciseWheelRotation` from the AWT `MouseWheelEvent`
 *    attached to the pointer event, and `MouseEvent`'s static initialiser
 *    calls `Toolkit.getDefaultToolkit()`. [WheelEventPatcher] adds a plain
 *    carrier, `androidx.compose.foundation.gestures.NucleusWheelEvent`, which
 *    those three readers accept first, so the Tao runtime never builds an AWT
 *    mouse event.
 * 3. **FileKit's Linux fallbacks** (`filekit-dialogs-jvm`): next to the XDG
 *    portal picker, FileKit builds an `AwtFilePicker` (`FileDialog`, whose
 *    X11 peer is a Swing `JTextField`) and a `SwingFilePicker`
 *    (`JFileChooser`) for when the portal is missing. Building them is enough
 *    for GraalVM to keep all of Swing: every picker call goes through an
 *    interface call whose receiver it cannot narrow.
 *    [FileKitLinuxFallbackPatcher] hands the portal picker in their place, so
 *    without a portal a pick fails instead of opening AWT or Swing (and the
 *    AWT toolkit) on top of a Tao window. macOS and Windows are unchanged.
 *
 * Plain bytecode, so HotSpot, ProGuard and GraalVM native-image all see the
 * same thing. A Skiko or Compose layout these patchers do not recognise is
 * handed through untouched with a warning: the app keeps working and starts
 * the AWT toolkit as before (the runtime falls back to the AWT wheel event
 * when it finds no carrier class). Build-time opt-out:
 * `-Pnucleus.compose.awtToolkitFree.patch=false`.
 */
@CacheableTransform
internal abstract class AwtToolkitFreeTransform : TransformAction<TransformParameters.None> {
    /**
     * The jar being transformed; only `skiko-awt-*`, `foundation-desktop-*`
     * and `filekit-dialogs-jvm*` are rewritten.
     */
    @get:Classpath
    @get:InputArtifact
    abstract val inputArtifact: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        val input = inputArtifact.get().asFile
        val patcher =
            when {
                MainUiDispatcherPatcher.matches(input.name) -> MainUiDispatcherPatcher::patchJar
                WheelEventPatcher.matches(input.name) -> WheelEventPatcher::patchJar
                FileKitLinuxFallbackPatcher.matches(input.name) -> FileKitLinuxFallbackPatcher::patchJar
                else -> null
            }
        if (patcher == null) {
            // Identity: hand the original artifact through without copying.
            outputs.file(inputArtifact)
            return
        }
        val output = outputs.file("${input.nameWithoutExtension}$PATCHED_JAR_SUFFIX.jar")
        val missing = patcher(input, output)
        if (missing != null) {
            Logging.getLogger(AwtToolkitFreeTransform::class.java).warn(
                "Nucleus: {} has no {}; it is left as is and may start the AWT toolkit. " +
                    "Update AwtToolkitFreeTransform for this Compose / Skiko / FileKit version.",
                input.name,
                missing,
            )
            input.copyTo(output, overwrite = true)
        }
    }
}

private const val PATCHED_JAR_SUFFIX = "-nucleus-awt-free"

/**
 * Marks jars run through [AwtToolkitFreeTransform]. Runtime classpaths
 * request `true`, plain jars default to `false`, and the transform bridges
 * the two.
 */
private val AWT_TOOLKIT_FREE_PATCHED: Attribute<Boolean> =
    Attribute.of("dev.nucleusframework.awt-toolkit-free", Boolean::class.javaObjectType)

/** Gradle property that skips the patch when set to `false`. */
private const val PATCH_OPT_OUT_PROPERTY = "nucleus.compose.awtToolkitFree.patch"

/**
 * Registers [AwtToolkitFreeTransform] and requests the patched variant on
 * every non-test runtime classpath of [project] — the same classpaths, with
 * the same exclusions, as [configureLcdTextDefaultTransform].
 */
internal fun configureAwtToolkitFreeTransform(project: Project) {
    val enabled =
        project.providers
            .gradleProperty(PATCH_OPT_OUT_PROPERTY)
            .map { it != "false" }
            .getOrElse(true)
    if (!enabled) return

    project.dependencies.registerTransform(AwtToolkitFreeTransform::class.java) { spec ->
        spec.from.attribute(AWT_TOOLKIT_FREE_PATCHED, false)
        spec.to.attribute(AWT_TOOLKIT_FREE_PATCHED, true)
    }
    requestPatchedRuntimeVariant(project, AWT_TOOLKIT_FREE_PATCHED)
}

/**
 * Copies [input] into [output], replacing the entries [patch] returns bytes
 * for and appending [extra] entries. [patch] sees every entry; an entry it
 * returns `null` for is copied unchanged.
 */
private fun rewriteJar(
    input: File,
    output: File,
    extra: Map<String, ByteArray>,
    patch: (name: String, bytes: ByteArray) -> ByteArray?,
) {
    JarFile(input).use { jar ->
        JarOutputStream(output.outputStream().buffered()).use { out ->
            for (entry in jar.entries()) {
                if (entry.name in extra) continue
                val bytes = jar.getInputStream(entry).use { it.readBytes() }
                out.putNextEntry(ZipEntry(entry.name))
                out.write(patch(entry.name, bytes) ?: bytes)
                out.closeEntry()
            }
            for ((name, bytes) in extra) {
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
        }
    }
}

/** Reads one jar entry, or `null` when it is absent. */
private fun readEntry(
    jar: File,
    name: String,
): ByteArray? =
    JarFile(jar).use { file ->
        file.getJarEntry(name)?.let { entry -> file.getInputStream(entry).use { it.readBytes() } }
    }

/** Whether [classBytes] declares [name][descriptor]. */
private fun declaresMethod(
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

/**
 * Skiko half of [AwtToolkitFreeTransform]: replaces the body of
 * `MainUIDispatcher_awtKt.getMainUIDispatcher()` and adds the generated
 * `NucleusMainUIDispatcher` to the jar.
 */
internal object MainUiDispatcherPatcher {
    private const val DISPATCH_FRAME_SIZE = 3
    private const val FACADE = "org/jetbrains/skiko/MainUIDispatcher_awtKt"
    private const val FACADE_ENTRY = "$FACADE.class"
    private const val GETTER = "getMainUIDispatcher"
    private const val COROUTINE_DISPATCHER = "kotlinx/coroutines/CoroutineDispatcher"
    private const val GETTER_DESC = "()L$COROUTINE_DISPATCHER;"

    /** Generated `org.jetbrains.skiko.NucleusMainUIDispatcher`. */
    const val DISPATCHER = "org/jetbrains/skiko/NucleusMainUIDispatcher"
    private const val DISPATCHER_ENTRY = "$DISPATCHER.class"
    private const val DISPATCH = "dispatch"
    private const val CONTEXT = "kotlin/coroutines/CoroutineContext"
    private const val EMPTY_CONTEXT = "kotlin/coroutines/EmptyCoroutineContext"
    private const val SWING_DISPATCHER = "org/jetbrains/skiko/SwingDispatcher"
    private const val DISPATCH_DESC = "(L$CONTEXT;Ljava/lang/Runnable;)V"
    private const val DISPATCHERS = "kotlinx/coroutines/Dispatchers"
    private const val MAIN_DISPATCHER = "kotlinx/coroutines/MainCoroutineDispatcher"

    /** `skiko-awt-0.156.1.jar`, not the `skiko-awt-runtime-<os>-<arch>` natives jar. */
    fun matches(name: String): Boolean =
        name.startsWith("skiko-awt-") &&
            !name.startsWith("skiko-awt-runtime") &&
            name.endsWith(".jar")

    /**
     * Rewrites [input] into [output]; returns what is missing (and writes
     * nothing) when the jar does not have the getter this patch replaces.
     */
    fun patchJar(
        input: File,
        output: File,
    ): String? {
        val facade = readEntry(input, FACADE_ENTRY)
        if (facade == null || !declaresMethod(facade, GETTER, GETTER_DESC)) return "$FACADE.$GETTER$GETTER_DESC"
        if (readEntry(input, "$SWING_DISPATCHER.class") == null) return SWING_DISPATCHER
        rewriteJar(input, output, mapOf(DISPATCHER_ENTRY to generateDispatcher())) { name, bytes ->
            if (name == FACADE_ENTRY) patchFacade(bytes) else null
        }
        return null
    }

    /** Replaces `getMainUIDispatcher()` with `return NucleusMainUIDispatcher.INSTANCE`. */
    fun patchFacade(classBytes: ByteArray): ByteArray {
        val reader = ClassReader(classBytes)
        val writer = ClassWriter(reader, 0)
        val visitor =
            object : ClassVisitor(Opcodes.ASM9, writer) {
                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor? {
                    if (name != GETTER || descriptor != GETTER_DESC) {
                        return super.visitMethod(access, name, descriptor, signature, exceptions)
                    }
                    super.visitMethod(access, name, descriptor, signature, exceptions).apply {
                        visitCode()
                        visitFieldInsn(Opcodes.GETSTATIC, DISPATCHER, "INSTANCE", "L$COROUTINE_DISPATCHER;")
                        visitInsn(Opcodes.ARETURN)
                        visitMaxs(1, 0)
                        visitEnd()
                    }
                    // Drop the original body (it returned SwingDispatcher.INSTANCE).
                    return null
                }
            }
        reader.accept(visitor, 0)
        return writer.toByteArray()
    }

    // Generates:
    //   public final class NucleusMainUIDispatcher extends CoroutineDispatcher {
    //       public static final CoroutineDispatcher INSTANCE;
    //       static {
    //           try {
    //               // Throws IllegalStateException when no module provides Dispatchers.Main:
    //               // Compose 1.13 no longer brings kotlinx-coroutines-swing, so a plain AWT
    //               // host may have none and keeps Skiko's own SwingDispatcher.
    //               Dispatchers.getMain().isDispatchNeeded(EmptyCoroutineContext.INSTANCE);
    //           } catch (IllegalStateException missing) {
    //               INSTANCE = SwingDispatcher.INSTANCE;
    //               return;
    //           }
    //           INSTANCE = new NucleusMainUIDispatcher();
    //       }
    //       private NucleusMainUIDispatcher() { super(); }
    //       public void dispatch(CoroutineContext context, Runnable block) {
    //           Dispatchers.getMain().dispatch(context, block);
    //       }
    //       public String toString() { return "Dispatchers.Main[MainUIDispatcher]"; }
    //   }
    // It always dispatches (isDispatchNeeded stays true), like Skiko's
    // SwingDispatcher: Tao's Dispatchers.Main runs inline on its own thread,
    // which would run a zero-delay postDelayed block inside its caller. It is
    // no Delay, so delay() schedules on kotlinx's DefaultExecutor and resumes
    // through dispatch — no javax.swing.Timer.
    @Suppress("LongMethod")
    fun generateDispatcher(): ByteArray {
        val cw = ClassWriter(0)
        cw.visit(
            Opcodes.V1_8,
            Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL or Opcodes.ACC_SUPER or Opcodes.ACC_SYNTHETIC,
            DISPATCHER,
            null,
            COROUTINE_DISPATCHER,
            null,
        )
        cw
            .visitField(
                Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
                "INSTANCE",
                "L$COROUTINE_DISPATCHER;",
                null,
                null,
            ).visitEnd()
        cw.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "()V", null, null).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, COROUTINE_DISPATCHER, "<init>", "()V", false)
            visitInsn(Opcodes.RETURN)
            visitMaxs(1, 1)
            visitEnd()
        }
        cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null).apply {
            val tryStart = Label()
            val tryEnd = Label()
            val missing = Label()
            visitCode()
            visitTryCatchBlock(tryStart, tryEnd, missing, "java/lang/IllegalStateException")
            visitLabel(tryStart)
            visitMethodInsn(Opcodes.INVOKESTATIC, DISPATCHERS, "getMain", "()L$MAIN_DISPATCHER;", false)
            visitFieldInsn(Opcodes.GETSTATIC, EMPTY_CONTEXT, "INSTANCE", "L$EMPTY_CONTEXT;")
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, COROUTINE_DISPATCHER, "isDispatchNeeded", "(L$CONTEXT;)Z", false)
            visitInsn(Opcodes.POP)
            visitLabel(tryEnd)
            visitTypeInsn(Opcodes.NEW, DISPATCHER)
            visitInsn(Opcodes.DUP)
            visitMethodInsn(Opcodes.INVOKESPECIAL, DISPATCHER, "<init>", "()V", false)
            visitFieldInsn(Opcodes.PUTSTATIC, DISPATCHER, "INSTANCE", "L$COROUTINE_DISPATCHER;")
            visitInsn(Opcodes.RETURN)
            visitLabel(missing)
            visitFrame(Opcodes.F_NEW, 0, arrayOf(), 1, arrayOf("java/lang/IllegalStateException"))
            visitInsn(Opcodes.POP)
            visitFieldInsn(Opcodes.GETSTATIC, SWING_DISPATCHER, "INSTANCE", "L$SWING_DISPATCHER;")
            visitFieldInsn(Opcodes.PUTSTATIC, DISPATCHER, "INSTANCE", "L$COROUTINE_DISPATCHER;")
            visitInsn(Opcodes.RETURN)
            visitMaxs(2, 0)
            visitEnd()
        }
        cw.visitMethod(Opcodes.ACC_PUBLIC, DISPATCH, DISPATCH_DESC, null, null).apply {
            visitCode()
            visitMethodInsn(Opcodes.INVOKESTATIC, DISPATCHERS, "getMain", "()L$MAIN_DISPATCHER;", false)
            visitVarInsn(Opcodes.ALOAD, 1)
            visitVarInsn(Opcodes.ALOAD, 2)
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, COROUTINE_DISPATCHER, DISPATCH, DISPATCH_DESC, false)
            visitInsn(Opcodes.RETURN)
            // Stack: Main, context, block. Locals: this, context, block.
            visitMaxs(DISPATCH_FRAME_SIZE, DISPATCH_FRAME_SIZE)
            visitEnd()
        }
        cw.visitMethod(Opcodes.ACC_PUBLIC, "toString", "()Ljava/lang/String;", null, null).apply {
            visitCode()
            visitLdcInsn("Dispatchers.Main[MainUIDispatcher]")
            visitInsn(Opcodes.ARETURN)
            visitMaxs(1, 1)
            visitEnd()
        }
        cw.visitEnd()
        return cw.toByteArray()
    }
}

/**
 * Foundation half of [AwtToolkitFreeTransform]: generates the
 * `NucleusWheelEvent` carrier and makes the three wheel readers of
 * `DesktopScrollable_desktopKt` return its values when a pointer event's
 * `nativeEvent` is one, before they look for an AWT `MouseWheelEvent`.
 */
internal object WheelEventPatcher {
    private const val SCROLLABLE = "androidx/compose/foundation/gestures/DesktopScrollable_desktopKt"
    private const val SCROLLABLE_ENTRY = "$SCROLLABLE.class"
    private const val POINTER_EVENT = "androidx/compose/ui/input/pointer/PointerEvent"

    /** Generated `androidx.compose.foundation.gestures.NucleusWheelEvent`. */
    const val CARRIER = "androidx/compose/foundation/gestures/NucleusWheelEvent"
    private const val CARRIER_ENTRY = "$CARRIER.class"
    private const val CARRIER_CTOR_DESC = "(IZZ)V"

    /** A patched reader: the method, and the carrier field it returns (with its return opcode). */
    private class Reader(
        val name: String,
        val descriptor: String,
        val field: String,
        val fieldDesc: String,
        val toReturn: (MethodVisitor) -> Unit,
    )

    private val readers =
        listOf(
            Reader("getScrollAmount", "(L$POINTER_EVENT;)F", "scrollAmount", "I") {
                it.visitInsn(Opcodes.I2F)
                it.visitInsn(Opcodes.FRETURN)
            },
            Reader("getShouldScrollByPage", "(L$POINTER_EVENT;)Z", "scrollByPage", "Z") {
                it.visitInsn(Opcodes.IRETURN)
            },
            Reader("isPreciseWheelRotation", "(L$POINTER_EVENT;)Z", "preciseWheelRotation", "Z") {
                it.visitInsn(Opcodes.IRETURN)
            },
        )

    /** `foundation-desktop-1.13.0.jar`. */
    fun matches(name: String): Boolean = name.startsWith("foundation-desktop-") && name.endsWith(".jar")

    /**
     * Rewrites [input] into [output]; returns what is missing (and writes
     * nothing) when a reader this patch hooks is absent — all or nothing, so
     * the runtime never hands Compose a carrier only some readers know.
     */
    fun patchJar(
        input: File,
        output: File,
    ): String? {
        val scrollable = readEntry(input, SCROLLABLE_ENTRY) ?: return SCROLLABLE_ENTRY
        readers.firstOrNull { !declaresMethod(scrollable, it.name, it.descriptor) }?.let {
            return "$SCROLLABLE.${it.name}${it.descriptor}"
        }
        rewriteJar(input, output, mapOf(CARRIER_ENTRY to generateCarrier())) { name, bytes ->
            if (name == SCROLLABLE_ENTRY) patchScrollable(bytes) else null
        }
        return null
    }

    // Prepends to each reader (a static method whose only local is the event):
    //   Object n = event.getNativeEvent();
    //   if (n instanceof NucleusWheelEvent) return ((NucleusWheelEvent) n).<field>;
    // The frame at the join is written by hand (EXPAND_FRAMES, no
    // COMPUTE_FRAMES): recomputing every frame of the class would need
    // Compose's type hierarchy.
    fun patchScrollable(classBytes: ByteArray): ByteArray {
        val reader = ClassReader(classBytes)
        val writer = ClassWriter(0)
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
                    val hook = readers.firstOrNull { it.name == name && it.descriptor == descriptor }
                    if (hook == null || access and Opcodes.ACC_STATIC == 0) return mv
                    return object : MethodVisitor(Opcodes.ASM9, mv) {
                        override fun visitCode() {
                            super.visitCode()
                            val notCarrier = Label()
                            visitVarInsn(Opcodes.ALOAD, 0)
                            visitMethodInsn(
                                Opcodes.INVOKEVIRTUAL,
                                POINTER_EVENT,
                                "getNativeEvent",
                                "()Ljava/lang/Object;",
                                false,
                            )
                            visitInsn(Opcodes.DUP)
                            visitTypeInsn(Opcodes.INSTANCEOF, CARRIER)
                            visitJumpInsn(Opcodes.IFEQ, notCarrier)
                            visitTypeInsn(Opcodes.CHECKCAST, CARRIER)
                            visitFieldInsn(Opcodes.GETFIELD, CARRIER, hook.field, hook.fieldDesc)
                            hook.toReturn(this)
                            visitLabel(notCarrier)
                            visitFrame(Opcodes.F_NEW, 1, arrayOf(POINTER_EVENT), 1, arrayOf("java/lang/Object"))
                            visitInsn(Opcodes.POP)
                        }

                        override fun visitMaxs(
                            maxStack: Int,
                            maxLocals: Int,
                        ) {
                            super.visitMaxs(maxOf(maxStack, 2), maxLocals)
                        }
                    }
                }
            }
        reader.accept(visitor, ClassReader.EXPAND_FRAMES)
        return writer.toByteArray()
    }

    // Generates:
    //   public final class NucleusWheelEvent {
    //       public final int scrollAmount;
    //       public final boolean scrollByPage;
    //       public final boolean preciseWheelRotation;
    //       public NucleusWheelEvent(int scrollAmount, boolean scrollByPage, boolean preciseWheelRotation)
    //   }
    // The runtime compiles against a stub of it (window-runtime's composeStubs).
    fun generateCarrier(): ByteArray {
        val cw = ClassWriter(0)
        cw.visit(
            Opcodes.V1_8,
            Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL or Opcodes.ACC_SUPER,
            CARRIER,
            null,
            "java/lang/Object",
            null,
        )
        val fields = listOf("scrollAmount" to "I", "scrollByPage" to "Z", "preciseWheelRotation" to "Z")
        for ((name, desc) in fields) {
            cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, desc, null, null).visitEnd()
        }
        cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", CARRIER_CTOR_DESC, null, null).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            fields.forEachIndexed { index, (name, desc) ->
                visitVarInsn(Opcodes.ALOAD, 0)
                visitVarInsn(Opcodes.ILOAD, index + 1)
                visitFieldInsn(Opcodes.PUTFIELD, CARRIER, name, desc)
            }
            visitInsn(Opcodes.RETURN)
            // Stack: this + one field value. Locals: this + the three fields.
            visitMaxs(2, fields.size + 1)
            visitEnd()
        }
        cw.visitEnd()
        return cw.toByteArray()
    }
}

/**
 * FileKit half of [AwtToolkitFreeTransform]: in
 * `PlatformFilePicker.Companion.createPlatformFilePicker()`, hands the
 * Linux picker its XDG portal picker where FileKit builds its two fallbacks,
 * `AwtFilePicker` and `SwingFilePicker`. Each `new X(); dup; X.<init>()`
 * becomes `aload <portal>`: one value of the same `PlatformFilePicker` type
 * on the stack either way, and no branch in between, so no frame changes.
 */
internal object FileKitLinuxFallbackPatcher {
    private const val PLATFORM = "io/github/vinceglb/filekit/dialogs/platform"
    private const val COMPANION_ENTRY = "$PLATFORM/PlatformFilePicker\$Companion.class"
    private const val FACTORY = "createPlatformFilePicker"

    /** FileKit's XDG portal picker, kept. */
    const val PORTAL_PICKER = "$PLATFORM/xdg/XdgFilePickerPortal"

    /** FileKit's AWT `FileDialog` fallback, no longer built (its X11 peer is a Swing `JTextField`). */
    const val AWT_PICKER = "$PLATFORM/awt/AwtFilePicker"

    /** FileKit's `JFileChooser` fallback, no longer built. */
    const val SWING_PICKER = "$PLATFORM/swing/SwingFilePicker"

    private val fallbacks = setOf(AWT_PICKER, SWING_PICKER)

    /** `filekit-dialogs-jvm.jar` (FileKit publishes it without a version), or a versioned copy. */
    fun matches(name: String): Boolean =
        (name == "filekit-dialogs-jvm.jar" || name.startsWith("filekit-dialogs-jvm-")) &&
            name.endsWith(".jar") &&
            !name.endsWith("-sources.jar")

    /**
     * Rewrites [input] into [output]; returns what is missing (and writes
     * nothing) unless the factory builds both fallbacks right after storing
     * the portal picker in a local.
     */
    fun patchJar(
        input: File,
        output: File,
    ): String? {
        val companion = readEntry(input, COMPANION_ENTRY) ?: return COMPANION_ENTRY
        val patched = patchCompanion(companion) ?: return "new $AWT_PICKER() / new $SWING_PICKER() in $FACTORY"
        rewriteJar(input, output, emptyMap()) { name, _ -> if (name == COMPANION_ENTRY) patched else null }
        return null
    }

    /** Returns the rewritten companion, or `null` when the factory does not have the expected shape. */
    fun patchCompanion(classBytes: ByteArray): ByteArray? {
        var swaps = 0
        var broken = false
        val reader = ClassReader(classBytes)
        val writer = ClassWriter(reader, 0)
        reader.accept(
            object : ClassVisitor(Opcodes.ASM9, writer) {
                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor {
                    val mv = super.visitMethod(access, name, descriptor, signature, exceptions)
                    if (name != FACTORY) return mv
                    return FallbackSwapper(mv, onSwap = { swaps++ }, onBroken = { broken = true })
                }
            },
            0,
        )
        return if (swaps == fallbacks.size && !broken) writer.toByteArray() else null
    }

    /**
     * Drops `new X; dup` for a fallback X and turns its `X.<init>()V` into
     * `aload <portal>`, the local the portal picker was just stored in. Any
     * other instruction in the middle of that triple marks it [onBroken].
     */
    private class FallbackSwapper(
        mv: MethodVisitor,
        private val onSwap: () -> Unit,
        private val onBroken: () -> Unit,
    ) : MethodVisitor(Opcodes.ASM9, mv) {
        private var portalBuilt = false
        private var portalLocal = -1
        private var skipped: String? = null
        private var dupSkipped = false

        private fun interrupt() {
            if (skipped != null) onBroken()
        }

        override fun visitTypeInsn(
            opcode: Int,
            type: String,
        ) {
            interrupt()
            if (opcode == Opcodes.NEW && type in fallbacks && portalLocal >= 0) {
                skipped = type
                dupSkipped = false
                return
            }
            super.visitTypeInsn(opcode, type)
        }

        override fun visitInsn(opcode: Int) {
            if (skipped != null && !dupSkipped && opcode == Opcodes.DUP) {
                dupSkipped = true
                return
            }
            interrupt()
            super.visitInsn(opcode)
        }

        override fun visitMethodInsn(
            opcode: Int,
            owner: String,
            name: String,
            descriptor: String,
            isInterface: Boolean,
        ) {
            val constructsSkipped =
                skipped == owner &&
                    dupSkipped &&
                    opcode == Opcodes.INVOKESPECIAL &&
                    name == "<init>" &&
                    descriptor == "()V"
            if (constructsSkipped) {
                skipped = null
                onSwap()
                super.visitVarInsn(Opcodes.ALOAD, portalLocal)
                return
            }
            interrupt()
            portalBuilt = opcode == Opcodes.INVOKESPECIAL && owner == PORTAL_PICKER && name == "<init>"
            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface)
        }

        override fun visitVarInsn(
            opcode: Int,
            varIndex: Int,
        ) {
            interrupt()
            if (portalBuilt && opcode == Opcodes.ASTORE) portalLocal = varIndex
            portalBuilt = false
            super.visitVarInsn(opcode, varIndex)
        }

        override fun visitFieldInsn(
            opcode: Int,
            owner: String,
            name: String,
            descriptor: String,
        ) {
            interrupt()
            super.visitFieldInsn(opcode, owner, name, descriptor)
        }

        override fun visitIntInsn(
            opcode: Int,
            operand: Int,
        ) {
            interrupt()
            super.visitIntInsn(opcode, operand)
        }

        override fun visitLdcInsn(value: Any?) {
            interrupt()
            super.visitLdcInsn(value)
        }

        override fun visitJumpInsn(
            opcode: Int,
            label: Label,
        ) {
            interrupt()
            super.visitJumpInsn(opcode, label)
        }

        override fun visitLabel(label: Label) {
            interrupt()
            super.visitLabel(label)
        }
    }
}
