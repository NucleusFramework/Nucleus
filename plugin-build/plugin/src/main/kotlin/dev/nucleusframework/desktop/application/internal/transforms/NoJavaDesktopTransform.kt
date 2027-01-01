// Prototype (docs/internals/no-java-desktop.md): one bytecode rule per method, descriptors spelled out.
@file:Suppress("TooManyFunctions", "CyclomaticComplexMethod", "MagicNumber", "LoopWithTooManyJumpStatements", "MaxLineLength", "SpreadOperator", "LargeClass")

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
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Handle
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.SimpleRemapper
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.FrameNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode
import java.io.File
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry

/**
 * **Prototype** (`nucleusOptimization { noJavaDesktop = true }`): lets Compose and Jewel run on a
 * runtime image without the `java.desktop` module. Each rule redirects a path that a Tao app takes
 * at run time, and that would throw `NoClassDefFoundError` for an AWT class, to
 * `dev.nucleusframework.internal.nojavadesktop.NoJavaDesktopHooks` (in `window-runtime`). Every
 * hook behaves as the original code when `java.desktop` is present.
 *
 * 1. **Catch types** (any class of a patched jar): a `catch (java.awt.HeadlessException)` makes the
 *    verifier load the exception class when the class is linked, so the whole class fails
 *    (Compose's `PlatformClipboard_desktopKt`, needed by every `RootNodeOwner`). The handler catches
 *    the AWT type's JDK superclass instead (`UnsupportedOperationException` for
 *    `HeadlessException`).
 * 2. **`awtEventOrNull`** (`AwtEvents_desktopKt`): returns `null` without the `instanceof
 *    java.awt.event.*` that would fail on any non-null native event.
 * 3. **Typed key events** (foundation's `isTypedEvent`): accepts `window-runtime`'s AWT-free key
 *    carrier before looking for an AWT `KEY_TYPED`.
 * 4. **Cursors** (any class): `PointerIcon(java.awt.Cursor(type))` and `AwtCursor(Cursor(type))`
 *    (Compose's `PointerIcon.Text` / `Hand` / ..., Jewel's `Link` and `SplitLayout`) become
 *    `NoJavaDesktopHooks.pointerIcon(type)`, a Tao cursor.
 * 5. **Jewel line heights** (`TextStylesKt.compute*LineHeightPx`): Inter's line height measured
 *    with Skia instead of `java.awt.Font` + `FontMetrics`, the same integers.
 *
 * Rules 6 to 17 are described where they are applied; 14 (an AWT argument a lambda ignores
 * becomes `Object`), 15 (FileKit's AWT window converter), 16 (generic signatures naming AWT) and
 * 17 (JNA's AWT handle methods) only matter to native images. 18 (`Toolkit.getScreenResolution()`)
 * is what Compose resources' `getString(Res.string...)` asks outside a composition.
 */
@CacheableTransform
internal abstract class NoJavaDesktopTransform : TransformAction<TransformParameters.None> {
    /** The jar being transformed; only Compose UI / foundation and Jewel jars are rewritten. */
    @get:Classpath
    @get:InputArtifact
    abstract val inputArtifact: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        val input = inputArtifact.get().asFile
        if (PATCHED_JAR_PREFIXES.none { input.name.startsWith(it) } || input.name.startsWith("skiko-awt-runtime") ||
            !input.name.endsWith(".jar")
        ) {
            outputs.file(inputArtifact)
            return
        }
        val output = outputs.file("${input.nameWithoutExtension}-nucleus-no-java-desktop.jar")
        val applied = mutableListOf<String>()
        JarFile(input).use { jar ->
            JarOutputStream(output.outputStream().buffered()).use { out ->
                for (entry in jar.entries()) {
                    val bytes = jar.getInputStream(entry).use { it.readBytes() }
                    val patched =
                        if (entry.name.endsWith(".class") && containsAwtReference(bytes)) {
                            NoJavaDesktopPatcher.patchClass(bytes, applied)
                        } else {
                            null
                        }
                    out.putNextEntry(ZipEntry(entry.name))
                    out.write(patched ?: bytes)
                    out.closeEntry()
                }
            }
        }
        Logging.getLogger(NoJavaDesktopTransform::class.java).info(
            "Nucleus noJavaDesktop: {}: {}",
            input.name,
            applied.ifEmpty { listOf("nothing to patch") }.joinToString(),
        )
    }
}

private val PATCHED_JAR_PREFIXES =
    listOf(
        "ui-desktop-",
        "ui-text-desktop-",
        "foundation-desktop-",
        // components-resources-desktop and components-splitpane-desktop both publish this file name.
        "library-desktop-",
        "jewel-",
        "skiko-awt-",
        "filekit-dialogs-jvm-",
        "jna-",
    )

private val AWT_NO_JAVA_DESKTOP_PATCHED: Attribute<Boolean> =
    Attribute.of("dev.nucleusframework.no-java-desktop", Boolean::class.javaObjectType)

/** Registers [NoJavaDesktopTransform] on the runtime classpaths (only with `noJavaDesktop`). */
internal fun configureNoJavaDesktopTransform(project: Project) {
    project.dependencies.registerTransform(NoJavaDesktopTransform::class.java) { spec ->
        spec.from.attribute(AWT_NO_JAVA_DESKTOP_PATCHED, false)
        spec.to.attribute(AWT_NO_JAVA_DESKTOP_PATCHED, true)
    }
    requestPatchedRuntimeVariant(project, AWT_NO_JAVA_DESKTOP_PATCHED)
}

/** A cheap pre-filter: the class's constant pool names a `java/awt/` or `javax/swing/` type. */
private fun containsAwtReference(bytes: ByteArray): Boolean =
    contains(bytes, AWT_NEEDLE) || contains(bytes, SWING_NEEDLE) || contains(bytes, SWING_DISPATCHER_NEEDLE) ||
        contains(bytes, FILEKIT_XDG_RESOLVER_NEEDLE)

private val SWING_DISPATCHER_NEEDLE = "org/jetbrains/skiko/SwingDispatcher".toByteArray()

/** FileKit's XDG picker names AWT only through its resolver class (rule 15). */
private val FILEKIT_XDG_RESOLVER_NEEDLE = "XdgFilePickerPortal\$resolveXdgPortalParent\$1".toByteArray()

private val SIGNATURE_CLASS = Regex("L([^;<.]+)")

private val AWT_NEEDLE = "java/awt/".toByteArray()
private val SWING_NEEDLE = "javax/swing/".toByteArray()

private fun contains(
    bytes: ByteArray,
    needle: ByteArray,
): Boolean {
    outer@ for (i in 0..bytes.size - needle.size) {
        for (j in needle.indices) if (bytes[i + j] != needle[j]) continue@outer
        return true
    }
    return false
}

internal object NoJavaDesktopPatcher {
    private const val HOOKS = "dev/nucleusframework/internal/nojavadesktop/NoJavaDesktopHooks"
    private const val POINTER_ICON = "androidx/compose/ui/input/pointer/PointerIcon"
    private const val POINTER_ICON_KT = "androidx/compose/ui/input/pointer/PointerIcon_desktopKt"
    private const val AWT_CURSOR_COMPOSE = "androidx/compose/ui/input/pointer/AwtCursor"
    private const val AWT_CURSOR = "java/awt/Cursor"
    private const val AWT_TOOLKIT = "java/awt/Toolkit"
    private const val AWT_EVENTS = "androidx/compose/ui/awt/AwtEvents_desktopKt"
    private const val DRAG_AND_DROP_KT = "androidx/compose/ui/draganddrop/DragAndDrop_desktopKt"
    private const val DRAG_AND_DROP_EVENT = "androidx/compose/ui/draganddrop/DragAndDropEvent"
    private const val TEXT_FIELD_KEY_INPUT = "androidx/compose/foundation/text/TextFieldKeyInput_desktopKt"
    private const val KEY_EVENT_KT = "androidx/compose/ui/input/key/KeyEvent_desktopKt"
    private const val INTERNAL_KEY_EVENT = "androidx/compose/ui/input/key/InternalKeyEvent"
    private const val JEWEL_TYPOGRAPHY_KT = "org/jetbrains/jewel/ui/component/TypographyKt"
    private const val JEWEL = "org/jetbrains/jewel/"
    private const val KEY_STROKE = "javax/swing/KeyStroke"
    private const val JEWEL_SHORTCUTS = "org/jetbrains/jewel/intui/standalone/menuShortcut/"
    private const val JEWEL_MENU_ACTION = "org/jetbrains/jewel/ui/component/ContextMenuItemOptionAction"
    private const val FILEKIT_XDG = "io/github/vinceglb/filekit/dialogs/platform/xdg/XdgFilePickerPortal"
    private const val FILEKIT_WINDOWS = "io/github/vinceglb/filekit/dialogs/platform/windows/WindowsFilePicker"
    private const val JNA_NATIVE = "com/sun/jna/Native"
    private const val FILEKIT_PARENT = "io/github/vinceglb/filekit/dialogs/FileKitDialogParent"
    private const val FUNCTION1 = "kotlin/jvm/functions/Function1"
    private const val LAMBDA_METAFACTORY = "java/lang/invoke/LambdaMetafactory"

    /** Methods returning a Swing / AWT value that may be `null`: `null` without java.desktop. */
    private val NULL_WHEN_ABSENT =
        setOf(
            // Skiko's Library.load() -> Setup.init(): Swing's system look and feel, which starts
            // the AWT toolkit; reachable from every native image (a no-op without Swing).
            "org/jetbrains/skiko/Actuals_awtKt.setSystemLookAndFeel",
            // Compose's default system clipboard (AWT Toolkit's); Tao installs its own.
            "androidx/compose/ui/platform/PlatformClipboard_desktopKt.systemClipboard_delegate\$lambda\$0",
        )

    // Rule 8. Jewel's menus keep their shortcuts ("Ctrl+A" with the menu open) as Swing KeyStrokes,
    // only built and compared: window-runtime's MenuKeyStroke takes their place in every Jewel class,
    // signatures included (`MenuController`, `MenuItemShortcutProvider`).
    private val MENU_KEY_STROKES =
        SimpleRemapper(Opcodes.ASM9, mapOf(KEY_STROKE to "dev/nucleusframework/internal/nojavadesktop/MenuKeyStroke"))

    /** AWT exception types caught by library code, and the JDK superclass caught instead. */
    private val CATCH_TYPES =
        mapOf(
            "java/awt/HeadlessException" to "java/lang/UnsupportedOperationException",
            "java/awt/AWTError" to "java/lang/Error",
            "java/awt/AWTException" to "java/lang/Exception",
            "java/awt/IllegalComponentStateException" to "java/lang/IllegalStateException",
        )

    /** Returns the patched class, or `null` when no rule applied. Appends what applied to [applied]. */
    fun patchClass(
        bytes: ByteArray,
        applied: MutableList<String>,
    ): ByteArray? {
        val node = ClassNode()
        val reader = ClassReader(bytes)
        val isStroke = reader.className.startsWith(JEWEL) && contains(bytes, KEY_STROKE.toByteArray())
        reader.accept(if (isStroke) ClassRemapper(node, MENU_KEY_STROKES) else node, ClassReader.EXPAND_FRAMES)
        var changed = patchClassShape(node, applied) || isStroke
        if (isStroke) applied += "menu key strokes in ${node.name}"
        for (method in node.methods) {
            val where = "${node.name}.${method.name}"
            if (rewriteCatchTypes(method)) {
                applied += "catch types in $where"
                changed = true
            }
            if (rewriteCursors(method)) {
                applied += "cursors in $where"
                changed = true
            }
            if (rewriteIsHeadless(method)) {
                applied += "static AWT calls in $where"
                changed = true
            }
            if (rewriteScreenResolution(method)) {
                applied += "screen resolution in $where"
                changed = true
            }
            if ("${node.name}.${method.name}" in NULL_WHEN_ABSENT) {
                prependAbsentReturnsNull(node, method)
                applied += where
                changed = true
            }
            if (node.name == "${JEWEL_SHORTCUTS}StandaloneMenuItemShortcutHintProvider" &&
                method.name == "getShortcutHint" && method.desc == "(L$JEWEL_MENU_ACTION;)Ljava/lang/String;"
            ) {
                prependJewelShortcutHint(node, method)
                applied += where
                changed = true
            }
            if (node.name == "androidx/compose/ui/text/intl/DesktopPlatformLocale_desktopKt" && method.name == "isRtl" &&
                method.desc == "(Landroidx/compose/ui/text/intl/Locale;)Z"
            ) {
                prependIsRtl(method)
                applied += where
                changed = true
            }
            if (node.name == "androidx/compose/ui/platform/DesktopUriHandler" && method.name == "openUri" &&
                method.desc == "(Ljava/lang/String;)V"
            ) {
                prependOpenUri(method)
                applied += where
                changed = true
            }
            if (node.name == "org/jetbrains/skiko/NucleusMainUIDispatcher" && method.name == "<clinit>" &&
                guardSwingDispatcherFallback(method)
            ) {
                applied += where
                changed = true
            }
            if (node.name == DRAG_AND_DROP_KT && method.name == "getAwtTransferable" &&
                method.desc == "(L$DRAG_AND_DROP_EVENT;)Ljava/awt/datatransfer/Transferable;"
            ) {
                prependDropTransferable(owner = node, method = method)
                applied += where
                changed = true
            }
            if (node.name == AWT_EVENTS && method.name.startsWith("getAwtEventOrNull")) {
                prependAbsentReturnsNull(node, method)
                applied += where
                changed = true
            }
            if (node.name == TEXT_FIELD_KEY_INPUT && method.name.startsWith("isTypedEvent") &&
                method.desc == "(Ljava/lang/Object;)Z"
            ) {
                prependTypedCarrier(node, method)
                applied += where
                changed = true
            }
            if (method.name == "<clinit>" && guardStaticAwtFields(node, method)) {
                applied += "static AWT fields in $where"
                changed = true
            }
            if ((node.name == FILEKIT_XDG && method.name == "resolveXdgPortalParent") ||
                (node.name == FILEKIT_WINDOWS && method.name == "resolveWindowsDialogHandle")
            ) {
                if (replaceAwtWindowResolver(node, method)) {
                    applied += where
                    changed = true
                }
            }
            if (rewriteJewelLineHeight(node, method)) {
                applied += where
                changed = true
            }
        }
        if (!changed) return null
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        node.accept(writer)
        return writer.toByteArray()
    }

    // Rule 1. The handler's frame names the caught type too; methods it calls on the exception
    // (getMessage, ...) are inherited, so their owner moves to the superclass as well.
    private fun rewriteCatchTypes(method: MethodNode): Boolean {
        val blocks = method.tryCatchBlocks.filter { it.type in CATCH_TYPES }
        if (blocks.isEmpty()) return false
        val renamed = blocks.map { it.type }.toSet()
        for (block in blocks) block.type = CATCH_TYPES.getValue(block.type)
        fun rename(value: Any): Any = if (value is String && value in renamed) CATCH_TYPES.getValue(value) else value
        for (insn in method.instructions) {
            when (insn) {
                is FrameNode -> {
                    insn.local = insn.local?.map { rename(it) }
                    insn.stack = insn.stack?.map { rename(it) }
                }
                is MethodInsnNode -> if (insn.owner in renamed && insn.name != "<init>") insn.owner = CATCH_TYPES.getValue(insn.owner)
                is TypeInsnNode -> if (insn.opcode == Opcodes.CHECKCAST && insn.desc in renamed) insn.desc = CATCH_TYPES.getValue(insn.desc)
            }
        }
        return true
    }

    // Rule 4. Matches, skipping labels / line numbers:
    //   NEW java/awt/Cursor, DUP, <int>, INVOKESPECIAL Cursor.<init>(I)V, INVOKESTATIC PointerIcon_desktopKt.PointerIcon(Cursor)
    //   NEW AwtCursor, DUP, NEW java/awt/Cursor, DUP, <int>, INVOKESPECIAL Cursor.<init>(I)V, INVOKESPECIAL AwtCursor.<init>(Cursor)V
    // and keeps only <int>, followed by INVOKESTATIC NoJavaDesktopHooks.pointerIcon(I).
    private fun rewriteCursors(method: MethodNode): Boolean {
        var changed = false
        val insns = method.instructions.toArray().filter { it.opcode >= 0 }
        var i = 0
        while (i < insns.size) {
            val factory = matchCursorFactory(insns, i)
            val ctor = if (factory == null) matchAwtCursorCtor(insns, i) else null
            val match = factory ?: ctor
            if (match == null) {
                i++
                continue
            }
            val push = match.single { it.isIntPush() }
            for (insn in match) if (insn !== push) method.instructions.remove(insn)
            method.instructions.insert(
                push,
                MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "pointerIcon", "(I)L$POINTER_ICON;", false),
            )
            changed = true
            i += match.size
        }
        return changed
    }

    private fun matchCursorFactory(
        insns: List<AbstractInsnNode>,
        i: Int,
    ): List<AbstractInsnNode>? {
        if (i + 4 >= insns.size) return null
        val m = insns.subList(i, i + 5)
        return m.takeIf {
            m[0].isNew(AWT_CURSOR) && m[1].opcode == Opcodes.DUP && m[2].isIntPush() &&
                m[3].isCall(Opcodes.INVOKESPECIAL, AWT_CURSOR, "<init>", "(I)V") &&
                m[4].isCall(Opcodes.INVOKESTATIC, POINTER_ICON_KT, "PointerIcon", "(L$AWT_CURSOR;)L$POINTER_ICON;")
        }
    }

    private fun matchAwtCursorCtor(
        insns: List<AbstractInsnNode>,
        i: Int,
    ): List<AbstractInsnNode>? {
        if (i + 6 >= insns.size) return null
        val m = insns.subList(i, i + 7)
        return m.takeIf {
            m[0].isNew(AWT_CURSOR_COMPOSE) && m[1].opcode == Opcodes.DUP && m[2].isNew(AWT_CURSOR) &&
                m[3].opcode == Opcodes.DUP && m[4].isIntPush() &&
                m[5].isCall(Opcodes.INVOKESPECIAL, AWT_CURSOR, "<init>", "(I)V") &&
                m[6].isCall(Opcodes.INVOKESPECIAL, AWT_CURSOR_COMPOSE, "<init>", "(L$AWT_CURSOR;)V")
        }
    }

    // Rule 6. A static initialiser that builds an AWT object for a static field (Jewel's
    // `TypographyKt.image`, a BufferedImage, kept the whole facade, `TextUnit.plus` included, from
    // initialising): for each straight-line `<expr>; PUTSTATIC F` whose field type is AWT,
    //   if (NoJavaDesktopHooks.absent()) { F = null; } else { F = <expr>; }
    // Only straight-line <clinit> code (no jump, frame or handler) is rewritten.
    private fun guardStaticAwtFields(
        owner: ClassNode,
        method: MethodNode,
    ): Boolean {
        if (method.tryCatchBlocks.isNotEmpty()) return false
        val all = method.instructions.toArray()
        if (all.any { it is JumpInsnNode || it is FrameNode || it.opcode == Opcodes.TABLESWITCH || it.opcode == Opcodes.LOOKUPSWITCH }) {
            return false
        }
        // Segments first (each starts after the previous PUTSTATIC), then the rewrite.
        val segments = mutableListOf<Pair<AbstractInsnNode, org.objectweb.asm.tree.FieldInsnNode>>()
        var segmentStart: AbstractInsnNode = method.instructions.first
        for (insn in all) {
            if (insn !is org.objectweb.asm.tree.FieldInsnNode || insn.opcode != Opcodes.PUTSTATIC) continue
            val type = Type.getType(insn.desc)
            if (type.sort == Type.OBJECT && insn.owner == owner.name && isJavaDesktopType(type.internalName)) {
                segments += segmentStart to insn
            }
            segmentStart = insn.next ?: break
        }
        for ((start, put) in segments) {
            val original = LabelNode()
            val end = LabelNode()
            method.instructions.insertBefore(
                start,
                InsnList().apply {
                    add(MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "absent", "()Z", false))
                    add(JumpInsnNode(Opcodes.IFEQ, original))
                    add(InsnNode(Opcodes.ACONST_NULL))
                    add(org.objectweb.asm.tree.FieldInsnNode(Opcodes.PUTSTATIC, put.owner, put.name, put.desc))
                    add(JumpInsnNode(Opcodes.GOTO, end))
                    add(original)
                    add(FrameNode(Opcodes.F_NEW, 0, emptyArray(), 0, emptyArray()))
                },
            )
            method.instructions.insert(
                put,
                InsnList().apply {
                    add(end)
                    add(FrameNode(Opcodes.F_NEW, 0, emptyArray(), 0, emptyArray()))
                },
            )
        }
        return segments.isNotEmpty()
    }

    private fun isJavaDesktopType(internalName: String): Boolean =
        !internalName.startsWith("java/awt/datatransfer/") &&
            (internalName.startsWith("java/awt/") || internalName.startsWith("javax/swing/"))

    // Rule 7. `GraphicsEnvironment.isHeadless()` (Jewel's text context menu drops Paste when
    // headless) becomes NoJavaDesktopHooks.isHeadless(): false without java.desktop (a Tao app has
    // a window and a native clipboard), AWT's answer otherwise.
    private fun rewriteIsHeadless(method: MethodNode): Boolean {
        var changed = false
        for (insn in method.instructions) {
            val hook = STATIC_AWT_CALLS.entries.firstOrNull { (call, _) -> insn.isCall(Opcodes.INVOKESTATIC, call[0], call[1], call[2]) }
            if (hook != null) {
                (insn as MethodInsnNode).owner = HOOKS
                insn.name = hook.value
                changed = true
            }
        }
        return changed
    }

    /** Static AWT calls (owner, name, descriptor) → the hook with the same descriptor. */
    private val STATIC_AWT_CALLS =
        mapOf(
            listOf("java/awt/GraphicsEnvironment", "isHeadless", "()Z") to "isHeadless",
            // Compose's Key.toString(), Jewel's shortcut hints.
            listOf("java/awt/event/KeyEvent", "getKeyText", "(I)Ljava/lang/String;") to "keyText",
        )

    // Rule 18. Compose resources' `getSystemEnvironment()`, behind every `getString(Res.string...)`
    // called outside a composition, reads the screen's density from the AWT toolkit:
    //   INVOKESTATIC Toolkit.getDefaultToolkit(), INVOKEVIRTUAL Toolkit.getScreenResolution()
    // becomes INVOKESTATIC NoJavaDesktopHooks.screenResolution().
    private fun rewriteScreenResolution(method: MethodNode): Boolean {
        val insns = method.instructions.toArray().filter { it.opcode >= 0 }
        val calls =
            insns.zipWithNext().filter { (toolkit, resolution) ->
                toolkit.isCall(Opcodes.INVOKESTATIC, AWT_TOOLKIT, "getDefaultToolkit", "()L$AWT_TOOLKIT;") &&
                    resolution.isCall(Opcodes.INVOKEVIRTUAL, AWT_TOOLKIT, "getScreenResolution", "()I")
            }
        for ((toolkit, resolution) in calls) {
            method.instructions.remove(toolkit)
            method.instructions.set(resolution, MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "screenResolution", "()I", false))
        }
        return calls.isNotEmpty()
    }

    // Rule 9. Jewel's menu shortcut hint ("Ctrl+C") is built from a Swing KeyStroke and AWT's
    // KeyEvent texts. Without java.desktop:
    //   return NoJavaDesktopHooks.jewelShortcutHint(action, Copy.class, Paste.class, Cut.class, SelectAll.class);
    // The classes are constants, so ProGuard renames them consistently.
    private fun prependJewelShortcutHint(
        owner: ClassNode,
        method: MethodNode,
    ) {
        val original = LabelNode()
        val locals = initialLocals(owner, method)
        method.instructions.insert(
            InsnList().apply {
                add(MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "absent", "()Z", false))
                add(JumpInsnNode(Opcodes.IFEQ, original))
                add(VarInsnNode(Opcodes.ALOAD, 1))
                for (kind in listOf("Copy", "Paste", "Cut", "SelectAll")) {
                    add(LdcInsnNode(Type.getObjectType(JEWEL_MENU_ACTION + "$" + kind + "MenuItemOptionAction")))
                }
                add(
                    MethodInsnNode(
                        Opcodes.INVOKESTATIC,
                        HOOKS,
                        "jewelShortcutHint",
                        "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/Class;Ljava/lang/Class;Ljava/lang/Class;)Ljava/lang/String;",
                        false,
                    ),
                )
                add(InsnNode(Opcodes.ARETURN))
                add(original)
                add(FrameNode(Opcodes.F_NEW, locals.size, locals, 0, emptyArray()))
            },
        )
    }

    // Rule 10: if (absent()) return NoJavaDesktopHooks.dropTransferable(event.getNativeEvent());
    //          <original>: its `instanceof java.awt.dnd.DropTarget*Event` would throw
    //          NoClassDefFoundError on the Tao drop carrier.
    private fun prependDropTransferable(
        owner: ClassNode,
        method: MethodNode,
    ) {
        val original = LabelNode()
        val locals = initialLocals(owner, method)
        method.instructions.insert(
            InsnList().apply {
                add(MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "absent", "()Z", false))
                add(JumpInsnNode(Opcodes.IFEQ, original))
                add(VarInsnNode(Opcodes.ALOAD, 0))
                add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, DRAG_AND_DROP_EVENT, "getNativeEvent", "()Ljava/lang/Object;", false))
                add(
                    MethodInsnNode(
                        Opcodes.INVOKESTATIC,
                        HOOKS,
                        "dropTransferable",
                        "(Ljava/lang/Object;)Ljava/awt/datatransfer/Transferable;",
                        false,
                    ),
                )
                add(InsnNode(Opcodes.ARETURN))
                add(original)
                add(FrameNode(Opcodes.F_NEW, locals.size, locals, 0, emptyArray()))
            },
        )
    }

    // Rule 2:  if (NoJavaDesktopHooks.absent()) return null;  <original>
    // Rule 13 (Compose's default UriHandler): java.awt.Desktop.browse.
    //   if (absent()) { NoJavaDesktopHooks.openUri(uri); return; }  <original>
    private fun prependOpenUri(method: MethodNode) {
        val original = LabelNode()
        val prefix =
            InsnList().apply {
                add(MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "absent", "()Z", false))
                add(JumpInsnNode(Opcodes.IFEQ, original))
                add(VarInsnNode(Opcodes.ALOAD, 1))
                add(MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "openUri", "(Ljava/lang/String;)V", false))
                add(InsnNode(Opcodes.RETURN))
                add(original)
                add(FrameNode(Opcodes.F_NEW, 2, arrayOf("androidx/compose/ui/platform/DesktopUriHandler", "java/lang/String"), 0, emptyArray()))
            }
        method.instructions.insert(prefix)
    }

    // Rule 12 (Compose's text direction): java.awt.ComponentOrientation decides RTL locales.
    //   if (absent()) return NoJavaDesktopHooks.isRtl(locale.getPlatformLocale());  <original>
    private fun prependIsRtl(method: MethodNode) {
        val original = LabelNode()
        val prefix =
            InsnList().apply {
                add(MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "absent", "()Z", false))
                add(JumpInsnNode(Opcodes.IFEQ, original))
                add(VarInsnNode(Opcodes.ALOAD, 0))
                add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, "androidx/compose/ui/text/intl/Locale", "getPlatformLocale", "()Ljava/util/Locale;", false))
                add(MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "isRtl", "(Ljava/util/Locale;)Z", false))
                add(InsnNode(Opcodes.IRETURN))
                add(original)
                add(FrameNode(Opcodes.F_NEW, 1, arrayOf("androidx/compose/ui/text/intl/Locale"), 0, emptyArray()))
            }
        method.instructions.insert(prefix)
    }

    // Rule 11 (AwtToolkitFreeTransform's generated dispatcher): its fallback when no module provides
    // Dispatchers.Main is Skiko's SwingDispatcher, which keeps Swing in every native image.
    //   catch (IllegalStateException e) { if (absent()) throw new IllegalStateException(); <fallback> }
    private fun guardSwingDispatcherFallback(method: MethodNode): Boolean {
        val fallback =
            method.instructions.firstOrNull {
                it is FieldInsnNode && it.opcode == Opcodes.GETSTATIC && it.owner == "org/jetbrains/skiko/SwingDispatcher"
            } ?: return false
        val original = LabelNode()
        val guard =
            InsnList().apply {
                add(MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "absent", "()Z", false))
                add(JumpInsnNode(Opcodes.IFEQ, original))
                add(TypeInsnNode(Opcodes.NEW, "java/lang/IllegalStateException"))
                add(InsnNode(Opcodes.DUP))
                add(MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "()V", false))
                add(InsnNode(Opcodes.ATHROW))
                add(original)
                add(FrameNode(Opcodes.F_NEW, 0, emptyArray(), 0, emptyArray()))
            }
        method.instructions.insertBefore(fallback, guard)
        return true
    }

    private fun prependAbsentReturnsNull(
        owner: ClassNode,
        method: MethodNode,
    ) {
        val original = LabelNode()
        val prefix =
            InsnList().apply {
                add(MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "absent", "()Z", false))
                add(JumpInsnNode(Opcodes.IFEQ, original))
                if (method.desc.endsWith(")V")) {
                    add(InsnNode(Opcodes.RETURN))
                } else {
                    add(InsnNode(Opcodes.ACONST_NULL))
                    add(InsnNode(Opcodes.ARETURN))
                }
                add(original)
                val locals = initialLocals(owner, method)
                add(FrameNode(Opcodes.F_NEW, locals.size, locals, 0, emptyArray()))
            }
        method.instructions.insert(prefix)
    }

    // Rule 3:  int s = NoJavaDesktopHooks.typedEventState(getInternal(e).getNativeEvent());
    //          if (s >= 0) return s != 0;  <original>
    private fun prependTypedCarrier(
        owner: ClassNode,
        method: MethodNode,
    ) {
        val original = LabelNode()
        val prefix =
            InsnList().apply {
                add(VarInsnNode(Opcodes.ALOAD, 0))
                add(
                    MethodInsnNode(
                        Opcodes.INVOKESTATIC,
                        KEY_EVENT_KT,
                        "getInternal-ZmokQxo",
                        "(Ljava/lang/Object;)L$INTERNAL_KEY_EVENT;",
                        false,
                    ),
                )
                add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, INTERNAL_KEY_EVENT, "getNativeEvent", "()Ljava/lang/Object;", false))
                add(MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "typedEventState", "(Ljava/lang/Object;)I", false))
                add(InsnNode(Opcodes.DUP))
                add(JumpInsnNode(Opcodes.IFLT, original))
                add(InsnNode(Opcodes.IRETURN))
                add(original)
                val locals = initialLocals(owner, method)
                add(FrameNode(Opcodes.F_NEW, locals.size, locals, 1, arrayOf(Opcodes.INTEGER)))
                add(InsnNode(Opcodes.POP))
            }
        method.instructions.insert(prefix)
    }

    // Rule 5. In a method that computes `TypographyKt.computeLineHeightPx(Font.createFont(..,
    // anchor.getClassLoader().getResourceAsStream("<font>.ttf")).deriveFont(size))`, prepends
    //   if (NoJavaDesktopHooks.absent()) { push NoJavaDesktopHooks.lineHeightPx(anchor, "<font>.ttf", size); goto after; }
    // where `after` is the instruction following the original computeLineHeightPx call (so the
    // method's own scaling and rounding still apply).
    private fun rewriteJewelLineHeight(
        owner: ClassNode,
        method: MethodNode,
    ): Boolean {
        if ((method.access and Opcodes.ACC_STATIC) == 0) return false
        val insns = method.instructions.toArray().filter { it.opcode >= 0 }
        val call =
            insns.singleOrNull {
                it.isCall(Opcodes.INVOKESTATIC, JEWEL_TYPOGRAPHY_KT, "computeLineHeightPx", "(Ljava/awt/Font;)I")
            } ?: return false
        val anchor = insns.filterIsInstance<LdcInsnNode>().firstOrNull { it.cst is Type }?.cst as? Type ?: return false
        val resource =
            insns.filterIsInstance<LdcInsnNode>().firstOrNull { (it.cst as? String)?.endsWith(".ttf") == true }?.cst as? String
                ?: return false
        val derive = insns.indexOfFirst { it is MethodInsnNode && it.owner == "java/awt/Font" && it.name == "deriveFont" }
        val size = insns.getOrNull(derive - 1) as? VarInsnNode ?: return false
        if (size.opcode != Opcodes.FLOAD) return false
        val after = LabelNode()
        val original = LabelNode()
        val locals = initialLocals(owner, method)
        method.instructions.insert(
            call,
            InsnList().apply {
                add(after)
                add(FrameNode(Opcodes.F_NEW, locals.size, locals, 1, arrayOf(Opcodes.INTEGER)))
            },
        )
        method.instructions.insert(
            InsnList().apply {
                add(MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "absent", "()Z", false))
                add(JumpInsnNode(Opcodes.IFEQ, original))
                add(LdcInsnNode(anchor))
                add(LdcInsnNode(resource))
                add(VarInsnNode(Opcodes.FLOAD, size.`var`))
                add(MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "lineHeightPx", "(Ljava/lang/Class;Ljava/lang/String;F)I", false))
                add(JumpInsnNode(Opcodes.GOTO, after))
                add(original)
                add(FrameNode(Opcodes.F_NEW, locals.size, locals, 0, emptyArray()))
            },
        )
        return true
    }

    // Rule 16. native-image registers the types named by the generic signatures of every class
    // it keeps for reflection or finds in the image heap (`ReflectionDataBuilder.
    // registerTypesForHeapType`), so `Function1<MouseEvent, Unit>` on Jewel's `OnMoveNode`
    // made `MouseEvent` reachable, whose `<clinit>` starts the toolkit. Only reflection reads
    // these attributes; the erased descriptors stay as they are.
    private fun dropAwtGenericSignatures(node: ClassNode): Boolean {
        var dropped = false
        fun clean(signature: String?): String? {
            if (signature == null || !namesJavaDesktopType(signature)) return signature
            dropped = true
            return null
        }
        node.signature = clean(node.signature)
        node.fields.forEach { it.signature = clean(it.signature) }
        node.methods.forEach { method ->
            method.signature = clean(method.signature)
            method.localVariables?.forEach { it.signature = clean(it.signature) }
        }
        return dropped
    }

    private fun namesJavaDesktopType(signature: String): Boolean =
        SIGNATURE_CLASS.findAll(signature).any { isJavaDesktopType(it.groupValues[1]) }

    /** Rules 14, 16 and 17, which change declarations rather than code. */
    private fun patchClassShape(
        node: ClassNode,
        applied: MutableList<String>,
    ): Boolean {
        var changed = false
        retypeUnusedLambdaParameters(node).forEach { name ->
            applied += "AWT lambda parameter in ${node.name}.$name"
            changed = true
        }
        if (node.name == JNA_NATIVE && node.methods.removeIf { m -> namesJavaDesktopType(m.desc) }) {
            applied += "AWT handle methods of ${node.name}"
            changed = true
        }
        if (dropAwtGenericSignatures(node)) {
            applied += "AWT generic signatures in ${node.name}"
            changed = true
        }
        return changed
    }

    // Rule 17 (patchClassShape). JNA's `Native.getWindowID(Window)`, `getComponentID(Component)`,
    // `getWindowPointer`, `getComponentPointer` and the native `getWindowHandle0(Component)` are
    // removed: the JNA metadata registers `Native` for reflection, which makes every one of its
    // methods queryable and their parameter types reachable. None of them can run without
    // java.desktop; a caller gets a NoSuchMethodError instead of a NoClassDefFoundError.

    // Rule 14. A lambda whose functional type names an AWT class but whose body ignores that
    // argument (Jewel's `Modifier.onMove { _: MouseEvent? -> }` hover tracking): the class
    // native-image generates for the lambda embeds the type, so `MouseEvent` and its static
    // initialiser (which starts the toolkit) become reachable even though Compose passes `null`.
    // The implementation method's parameter and the call site's instantiated type become `Object`.
    // A lambda *returning* an AWT type is retyped to return `Object` the same way, whatever its
    // body: an `areturn` of any reference verifies against `Object`. Compose's
    // `LocalAwtWindow = staticCompositionLocalOf<Window?> { null }` failed `LocalAwtWindowKt.<clinit>`
    // on the JVM (LambdaMetafactory resolves the impl method type), and filament-compose reads it.
    private fun retypeUnusedLambdaParameters(node: ClassNode): List<String> {
        val retyped = mutableListOf<String>()
        for (method in node.methods) {
            for (insn in method.instructions) {
                if (insn !is InvokeDynamicInsnNode || insn.bsm.owner != LAMBDA_METAFACTORY || insn.bsmArgs.size < 3) continue
                val impl = insn.bsmArgs[1] as? Handle ?: continue
                val instantiated = insn.bsmArgs[2] as? Type ?: continue
                if (impl.owner != node.name || impl.tag != Opcodes.H_INVOKESTATIC) continue
                val target = node.methods.firstOrNull { it.name == impl.name && it.desc == impl.desc } ?: continue
                // Kotlin's own lambda bodies (`f$lambda$0`, private static, not synthetic).
                if ("\$lambda\$" !in target.name || (target.access and Opcodes.ACC_PRIVATE) == 0) continue
                val implArgs = Type.getArgumentTypes(impl.desc)
                val samArgs = instantiated.argumentTypes
                val firstSam = implArgs.size - samArgs.size
                if (firstSam < 0) continue
                val newImplArgs = implArgs.copyOf()
                val newSamArgs = samArgs.copyOf()
                for (i in samArgs.indices) {
                    val arg = implArgs[firstSam + i]
                    if (arg.sort != Type.OBJECT || !isJavaDesktopType(arg.internalName)) continue
                    val slot = implArgs.take(firstSam + i).sumOf { it.size }
                    if (target.instructions.any { it is VarInsnNode && it.`var` == slot }) continue
                    newImplArgs[firstSam + i] = OBJECT_TYPE
                    newSamArgs[i] = OBJECT_TYPE
                }
                val implReturn = Type.getReturnType(impl.desc)
                val awtReturn = implReturn.sort == Type.OBJECT && isJavaDesktopType(implReturn.internalName)
                val newReturn = if (awtReturn) OBJECT_TYPE else implReturn
                val newSamReturn =
                    if (awtReturn && instantiated.returnType == implReturn) OBJECT_TYPE else instantiated.returnType
                if (newImplArgs.contentEquals(implArgs) && !awtReturn) continue
                val newDesc = Type.getMethodDescriptor(newReturn, *newImplArgs)
                retypeMethod(target, implArgs, newImplArgs, newDesc)
                insn.bsmArgs[1] = Handle(impl.tag, impl.owner, impl.name, newDesc, impl.isInterface)
                insn.bsmArgs[2] = Type.getMethodType(newSamReturn, *newSamArgs)
                retyped += target.name
            }
        }
        return retyped
    }

    private val OBJECT_TYPE: Type = Type.getObjectType("java/lang/Object")

    /** [target] takes [newArgs] instead of [oldArgs]: descriptor, frames and debug locals follow. */
    private fun retypeMethod(
        target: MethodNode,
        oldArgs: Array<Type>,
        newArgs: Array<Type>,
        newDesc: String,
    ) {
        target.desc = newDesc
        target.signature = null
        var slot = 0
        for (i in oldArgs.indices) {
            if (oldArgs[i] != newArgs[i]) {
                val oldName = oldArgs[i].internalName
                for (insn in target.instructions) {
                    if (insn is FrameNode && insn.local != null && slot < insn.local.size && insn.local[slot] == oldName) {
                        insn.local[slot] = "java/lang/Object"
                    }
                }
                target.localVariables?.filter { it.index == slot }?.forEach { it.desc = "Ljava/lang/Object;" }
            }
            slot += oldArgs[i].size
        }
    }

    // Rule 15. FileKit's pickers hand `FileKitDialogParent` a function that turns an AWT parent
    // window into a handle with JNA (`Native.getWindowID` / `getWindowPointer`), which reaches
    // AWT's whole peer code in a native image. Without java.desktop no parent can be AWT (only
    // `FileKitDialogParent.Awt` calls it), so the function becomes one that returns `null`:
    //   if (absent()) push NoJavaDesktopHooks.noAwtWindowResolver(); else <original>
    private fun replaceAwtWindowResolver(
        owner: ClassNode,
        method: MethodNode,
    ): Boolean {
        val push =
            method.instructions.firstOrNull {
                (it is FieldInsnNode && it.opcode == Opcodes.GETSTATIC && it.owner.startsWith("${owner.name}\$")) ||
                    (it is InvokeDynamicInsnNode && Type.getReturnType(it.desc).internalName == FUNCTION1)
            } ?: return false
        val last = push.next?.takeIf { it is TypeInsnNode && it.opcode == Opcodes.CHECKCAST && it.desc == FUNCTION1 } ?: push
        val original = LabelNode()
        val after = LabelNode()
        val locals = initialLocals(owner, method)
        method.instructions.insertBefore(
            push,
            InsnList().apply {
                add(MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "absent", "()Z", false))
                add(JumpInsnNode(Opcodes.IFEQ, original))
                add(MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "noAwtWindowResolver", "()L$FUNCTION1;", false))
                add(JumpInsnNode(Opcodes.GOTO, after))
                add(original)
                add(FrameNode(Opcodes.F_NEW, locals.size, locals, 1, arrayOf(FILEKIT_PARENT)))
            },
        )
        method.instructions.insert(
            last,
            InsnList().apply {
                add(after)
                add(FrameNode(Opcodes.F_NEW, locals.size, locals, 2, arrayOf(FILEKIT_PARENT, FUNCTION1)))
            },
        )
        return true
    }

    /** The verifier's locals at a method's entry (static or instance), in ASM frame notation. */
    private fun initialLocals(
        owner: ClassNode,
        method: MethodNode,
    ): Array<Any> {
        val locals = mutableListOf<Any>()
        if ((method.access and Opcodes.ACC_STATIC) == 0) locals += owner.name
        for (arg in Type.getArgumentTypes(method.desc)) {
            locals +=
                when (arg.sort) {
                    Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> Opcodes.INTEGER
                    Type.FLOAT -> Opcodes.FLOAT
                    Type.LONG -> Opcodes.LONG
                    Type.DOUBLE -> Opcodes.DOUBLE
                    Type.ARRAY -> arg.descriptor
                    else -> arg.internalName
                }
        }
        return locals.toTypedArray()
    }

    private fun AbstractInsnNode.isNew(type: String) = this is TypeInsnNode && opcode == Opcodes.NEW && desc == type

    private fun AbstractInsnNode.isIntPush() =
        opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5 ||
            (this is IntInsnNode && (opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH))

    private fun AbstractInsnNode.isCall(
        opcode: Int,
        owner: String,
        name: String,
        desc: String,
    ) = this is MethodInsnNode && this.opcode == opcode && this.owner == owner && this.name == name && this.desc == desc

    /** For tests and the report: the rules [patchClass] applies to [file] (a jar), without writing it. */
    fun describe(file: File): List<String> {
        val applied = mutableListOf<String>()
        JarFile(file).use { jar ->
            for (entry in jar.entries()) {
                if (!entry.name.endsWith(".class")) continue
                val bytes = jar.getInputStream(entry).use { it.readBytes() }
                if (containsAwtReference(bytes)) patchClass(bytes, applied)
            }
        }
        return applied
    }
}
