package dev.nucleusframework.desktop.application.internal.transforms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile

/**
 * Regression canary for [AwtToolkitFreeTransform]: runs the patchers against
 * the *real* `skiko-awt`, `foundation-desktop` and `filekit-dialogs-jvm` artifacts the consumers
 * resolve, loads the patched classes with their real dependencies (so the JVM
 * verifier checks the rewritten methods) and calls them.
 */
class AwtToolkitFreeTransformTest {
    @Test
    fun `skiko's main UI dispatcher forwards to Dispatchers Main and always dispatches`() {
        withPatchedClasspath(withMainDispatcher = true) { loader ->
            val dispatcher = mainUiDispatcher(loader)
            assertEquals(MainUiDispatcherPatcher.DISPATCHER.replace('/', '.'), dispatcher.javaClass.name)
            assertEquals("Dispatchers.Main[MainUIDispatcher]", dispatcher.toString())

            val dispatcherClass = Class.forName("kotlinx.coroutines.CoroutineDispatcher", true, loader)
            val context = Class.forName("kotlin.coroutines.CoroutineContext", true, loader)
            val empty =
                Class
                    .forName("kotlin.coroutines.EmptyCoroutineContext", true, loader)
                    .getField("INSTANCE")
                    .get(null)
            assertEquals(true, dispatcherClass.getMethod("isDispatchNeeded", context).invoke(dispatcher, empty))
            // Dispatchers.Main is Swing's here (kotlinx-coroutines-swing, no Tao factory on this
            // classpath): the block must arrive through it.
            val ran = CountDownLatch(1)
            var thread: String? = null
            dispatcherClass
                .getMethod("dispatch", context, Runnable::class.java)
                .invoke(
                    dispatcher,
                    empty,
                    Runnable {
                        thread = Thread.currentThread().name
                        ran.countDown()
                    },
                )
            assertTrue("the dispatched block never ran", ran.await(10, TimeUnit.SECONDS))
            assertTrue("ran on $thread, not Dispatchers.Main (Swing)", thread!!.startsWith("AWT-EventQueue"))
        }
    }

    @Test
    fun `without a Dispatchers Main module skiko keeps its SwingDispatcher`() {
        withPatchedClasspath(withMainDispatcher = false) { loader ->
            assertEquals("org.jetbrains.skiko.SwingDispatcher", mainUiDispatcher(loader).javaClass.name)
        }
    }

    private fun mainUiDispatcher(loader: ClassLoader): Any =
        Class
            .forName("org.jetbrains.skiko.MainUIDispatcher_awtKt", true, loader)
            .getMethod("getMainUIDispatcher")
            .invoke(null)

    @Test
    fun `foundation's wheel readers take the carrier first and keep their AWT path`() {
        withPatchedClasspath(withMainDispatcher = false) { loader ->
            val scrollable =
                Class.forName("androidx.compose.foundation.gestures.DesktopScrollable_desktopKt", true, loader)
            val pointerEvent = Class.forName("androidx.compose.ui.input.pointer.PointerEvent", true, loader)
            val carrierClass = Class.forName(WheelEventPatcher.CARRIER.replace('/', '.'), true, loader)
            fun reader(name: String) = scrollable.getDeclaredMethod(name, pointerEvent).apply { isAccessible = true }

            val carrier =
                carrierClass
                    .getConstructor(Int::class.java, Boolean::class.java, Boolean::class.java)
                    .newInstance(5, true, true)
            val withCarrier = pointerEventWith(pointerEvent, carrier)
            assertEquals(5f, reader("getScrollAmount").invoke(null, withCarrier))
            assertEquals(true, reader("getShouldScrollByPage").invoke(null, withCarrier))
            assertEquals(true, reader("isPreciseWheelRotation").invoke(null, withCarrier))

            // No native event: the original bodies' defaults.
            val bare = pointerEventWith(pointerEvent, null)
            assertEquals(1f, reader("getScrollAmount").invoke(null, bare))
            assertEquals(false, reader("getShouldScrollByPage").invoke(null, bare))
            assertEquals(false, reader("isPreciseWheelRotation").invoke(null, bare))
        }
    }

    @Test
    fun `filekit's Linux picker falls back to its portal picker, not AWT or Swing`() {
        val patched = Files.createTempFile("filekit-patched", ".jar").toFile().apply { deleteOnExit() }
        assertNull(FileKitLinuxFallbackPatcher.patchJar(fileKit, patched))
        val companion = "io/github/vinceglb/filekit/dialogs/platform/PlatformFilePicker\$Companion.class"
        val bytes = JarFile(patched).use { jar -> jar.getInputStream(jar.getJarEntry(companion)).readBytes() }
        val built = allocationsIn(bytes, "createPlatformFilePicker")
        assertFalse("SwingFilePicker is still built: $built", FileKitLinuxFallbackPatcher.SWING_PICKER in built)
        assertFalse("AwtFilePicker is still built: $built", FileKitLinuxFallbackPatcher.AWT_PICKER in built)
        assertTrue("no portal picker built: $built", FileKitLinuxFallbackPatcher.PORTAL_PICKER in built)
        // Already patched: nothing left to swap, reported and not written again.
        val again = Files.createTempFile("filekit-again", ".jar").toFile().apply { deleteOnExit() }
        assertNotNull(FileKitLinuxFallbackPatcher.patchJar(patched, again))

        val urls = classpath.map { if (it == fileKit) patched else it }.map { it.toURI().toURL() }
        URLClassLoader(urls.toTypedArray(), ClassLoader.getPlatformClassLoader()).use { loader ->
            // Initialising the companion runs the verifier on the rewritten factory.
            val companionClass =
                Class.forName("io.github.vinceglb.filekit.dialogs.platform.PlatformFilePicker\$Companion", true, loader)
            val factory = companionClass.getDeclaredMethod("createPlatformFilePicker").apply { isAccessible = true }
            val instance = companionClass.getDeclaredField("\$\$INSTANCE").apply { isAccessible = true }.get(null)
            val picker = factory.invoke(instance)
            if (System.getProperty("os.name").startsWith("Linux")) {
                fun field(name: String) =
                    picker.javaClass
                        .getDeclaredField(name)
                        .apply { isAccessible = true }
                        .get(picker)
                val portal = field("xdgFilePickerPortal")
                assertEquals(FileKitLinuxFallbackPatcher.PORTAL_PICKER.replace('/', '.'), portal.javaClass.name)
                assertTrue("AWT fallback is not the portal picker", field("awtFilePicker") === portal)
                assertTrue("Swing fallback is not the portal picker", field("swingFilePicker") === portal)
            }
        }
    }

    @Test
    fun `jars without the patched members are reported and not written`() {
        val unrelated = classpath.first { it.name.startsWith("ui-text-desktop-") }
        val output = Files.createTempFile("awt-free", ".jar").toFile().apply { deleteOnExit() }
        assertNotNull(MainUiDispatcherPatcher.patchJar(unrelated, output))
        assertNotNull(WheelEventPatcher.patchJar(unrelated, output))
        assertNotNull(FileKitLinuxFallbackPatcher.patchJar(unrelated, output))
    }

    @Test
    fun `only the patched artifacts match`() {
        assertTrue(MainUiDispatcherPatcher.matches("skiko-awt-0.156.1.jar"))
        assertFalse(MainUiDispatcherPatcher.matches("skiko-awt-runtime-linux-x64-0.156.1.jar"))
        assertTrue(WheelEventPatcher.matches("foundation-desktop-1.13.0.jar"))
        assertFalse(WheelEventPatcher.matches("foundation-layout-desktop-1.13.0.jar"))
        assertTrue(FileKitLinuxFallbackPatcher.matches("filekit-dialogs-jvm.jar"))
        assertTrue(FileKitLinuxFallbackPatcher.matches("filekit-dialogs-jvm-0.17.1.jar"))
        assertFalse(FileKitLinuxFallbackPatcher.matches("filekit-dialogs-jvm-sources.jar"))
        assertFalse(FileKitLinuxFallbackPatcher.matches("filekit-dialogs-compose-jvm-0.17.1.jar"))
    }

    @Test
    fun `patching is idempotent on the entry list`() {
        val once = Files.createTempFile("foundation-once", ".jar").toFile().apply { deleteOnExit() }
        val twice = Files.createTempFile("foundation-twice", ".jar").toFile().apply { deleteOnExit() }
        assertNull(WheelEventPatcher.patchJar(foundation, once))
        assertNull(WheelEventPatcher.patchJar(once, twice))
        assertEquals(entryNames(once), entryNames(twice))
    }

    private fun pointerEventWith(
        type: Class<*>,
        nativeEvent: Any?,
    ): Any {
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val event = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type)
        type.getDeclaredField("nativeEvent").apply { isAccessible = true }.set(event, nativeEvent)
        return event
    }

    private fun withPatchedClasspath(
        withMainDispatcher: Boolean,
        block: (URLClassLoader) -> Unit,
    ) {
        val patchedSkiko = Files.createTempFile("skiko-awt-patched", ".jar").toFile().apply { deleteOnExit() }
        assertNull(MainUiDispatcherPatcher.patchJar(skiko, patchedSkiko))
        val patchedFoundation = Files.createTempFile("foundation-patched", ".jar").toFile().apply { deleteOnExit() }
        assertNull(WheelEventPatcher.patchJar(foundation, patchedFoundation))
        val urls =
            classpath
                .filter { withMainDispatcher || !it.name.startsWith("kotlinx-coroutines-swing") }
                .map {
                    when (it) {
                        skiko -> patchedSkiko
                        foundation -> patchedFoundation
                        else -> it
                    }
                }.map { it.toURI().toURL() }
        // Platform parent: the plugin's own test classpath must not leak classes in.
        URLClassLoader(urls.toTypedArray(), ClassLoader.getPlatformClassLoader()).use(block)
    }

    /** The types [method] of [classBytes] allocates with `new`, in order. */
    private fun allocationsIn(
        classBytes: ByteArray,
        method: String,
    ): List<String> {
        val types = mutableListOf<String>()
        ClassReader(classBytes).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor? =
                    if (name != method) {
                        null
                    } else {
                        object : MethodVisitor(Opcodes.ASM9) {
                            override fun visitTypeInsn(
                                opcode: Int,
                                type: String,
                            ) {
                                if (opcode == Opcodes.NEW) types += type
                            }
                        }
                    }
            },
            0,
        )
        return types
    }

    private fun entryNames(jar: File): List<String> =
        JarFile(jar).use { file -> file.entries().toList().map { it.name } }

    private companion object {
        val classpath: List<File> by lazy {
            checkNotNull(System.getProperty("test.awtfree.classpath")) {
                "test.awtfree.classpath system property not set (see test-analysis-libraries.gradle.kts)"
            }.split(File.pathSeparator).filter { it.isNotBlank() }.map(::File)
        }
        val skiko: File by lazy { classpath.first { MainUiDispatcherPatcher.matches(it.name) } }
        val foundation: File by lazy { classpath.first { WheelEventPatcher.matches(it.name) } }
        val fileKit: File by lazy { classpath.first { FileKitLinuxFallbackPatcher.matches(it.name) } }
    }
}
