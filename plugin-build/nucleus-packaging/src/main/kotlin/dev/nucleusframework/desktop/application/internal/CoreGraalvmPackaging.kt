package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.ProcessExecutor
import dev.nucleusframework.desktop.application.internal.files.skikoLibraryFileName
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.findExecutableInPath
import java.io.File
import java.util.jar.JarFile

/**
 * Shared GraalVM Native Image runtime staging constants and helpers (AWT companion libraries,
 * Skiko/ICU extraction, and Linux ELF RPATH/strip post-processing) used by `:plugin` and `:cli`.
 */
public object CoreGraalvmPackaging {
    /** Default JVM/native-image flags injected when launching or compiling a GraalVM desktop app. */
    public val GRAALVM_DEFAULT_JVM_ARGS: List<String> = defaultDesktopJvmArgs(includeNativeAccess = false)

    /** AWT/Java2D shared libraries copied beside the Linux native image binary. */
    public val LINUX_AWT_LIBS: List<String> =
        listOf(
            "libawt.so",
            "libawt_headless.so",
            "libawt_xawt.so",
            "libfontmanager.so",
            "libfreetype.so",
            "libjava.so",
            "libjavajpeg.so",
            "libjawt.so",
            "libjsound.so",
            "liblcms.so",
            "libmlib_image.so",
            "libsplashscreen.so",
        )

    /** AWT/Java2D dynamic libraries copied into `Contents/MacOS/` inside the macOS `.app` bundle. */
    public val MACOS_AWT_DYLIBS: List<String> =
        listOf(
            "libawt.dylib",
            "libawt_lwawt.dylib",
            "libfontmanager.dylib",
            "libfreetype.dylib",
            "libjava.dylib",
            "libjavajpeg.dylib",
            "libjawt.dylib",
            "libjsound.dylib",
            "liblcms.dylib",
            "libmlib_image.dylib",
            "libosxapp.dylib",
            "libsplashscreen.dylib",
        )

    /** AWT/Java2D DLLs copied beside the Windows native image `.exe`. */
    public val WINDOWS_AWT_DLLS: List<String> =
        listOf(
            "awt.dll",
            "java.dll",
            "javajpeg.dll",
            "jsound.dll",
            "fontmanager.dll",
            "freetype.dll",
            "lcms.dll",
            "mlib_image.dll",
            "splashscreen.dll",
            "javaaccessbridge.dll",
            "jawt.dll",
        )

    /** Copies platform AWT/JVM/fontconfig companion libraries from [graalHome] into [distDir]. */
    public fun copyGuiCompanionLibs(
        graalHome: File,
        distDir: File,
        os: OS = currentOS,
    ) {
        when (os) {
            OS.Linux -> copyLinuxCompanionLibs(graalHome, distDir)
            OS.MacOS -> copyMacCompanionLibs(graalHome, distDir)
            OS.Windows -> copyWindowsCompanionLibs(graalHome, distDir)
        }
    }

    private fun copyLinuxCompanionLibs(
        graalHome: File,
        distDir: File,
    ) {
        val libDir = graalHome.resolve("lib")
        copyListedFiles(libDir, distDir, LINUX_AWT_LIBS)
        libDir.resolve("server/libjvm.so").takeIf { it.isFile }?.copyTo(distDir.resolve("libjvm.so"), overwrite = true)
        libDir.resolve("libjawt.so").takeIf { it.isFile }?.copyTo(
            distDir.resolve("lib/libjawt.so").apply { parentFile?.mkdirs() },
            overwrite = true,
        )
        libDir.resolve("fontconfig.bfc").takeIf { it.isFile }?.copyTo(
            distDir.resolve("lib/fontconfig.bfc").apply { parentFile?.mkdirs() },
            overwrite = true,
        )
    }

    private fun copyMacCompanionLibs(
        graalHome: File,
        distDir: File,
    ) {
        val libDir = graalHome.resolve("lib")
        copyListedFiles(libDir, distDir, MACOS_AWT_DYLIBS)
        libDir
            .resolve("server/libjvm.dylib")
            .takeIf { it.isFile }
            ?.copyTo(distDir.resolve("libjvm.dylib"), overwrite = true)
        libDir.resolve("libjawt.dylib").takeIf { it.isFile }?.copyTo(
            distDir.resolve("lib/libjawt.dylib").apply { parentFile?.mkdirs() },
            overwrite = true,
        )
    }

    private fun copyWindowsCompanionLibs(
        graalHome: File,
        distDir: File,
    ) {
        val binDir = graalHome.resolve("bin")
        copyListedFiles(binDir, distDir, WINDOWS_AWT_DLLS)
        binDir.resolve("server/jvm.dll").takeIf { it.isFile }?.copyTo(distDir.resolve("jvm.dll"), overwrite = true)
        binDir.resolve("jawt.dll").takeIf { it.isFile }?.copyTo(
            distDir.resolve("bin/jawt.dll").apply { parentFile?.mkdirs() },
            overwrite = true,
        )
        graalHome.resolve("lib/fontconfig.bfc").takeIf { it.isFile }?.copyTo(
            distDir.resolve("lib/fontconfig.bfc").apply { parentFile?.mkdirs() },
            overwrite = true,
        )
    }

    /** Extracts Skiko native library (and `icudtl.dat` on Windows) from [uberJar] into [distDir]`/lib` or `bin`. */
    public fun extractSkikoAndIcuForGraalvm(
        uberJar: File,
        distDir: File,
        os: OS = currentOS,
        arch: Arch = currentArch,
    ) {
        if (!uberJar.isFile) return
        val skikoLibName = skikoLibraryFileName(os, arch)
        val targetSubdir = if (os == OS.Windows) distDir.resolve("bin") else distDir.resolve("lib")
        targetSubdir.mkdirs()
        val wanted = if (os == OS.Windows) setOf(skikoLibName, "icudtl.dat") else setOf(skikoLibName)
        runCatching {
            JarFile(uberJar).use { jf ->
                for (name in wanted) {
                    val entry = jf.getEntry(name) ?: continue
                    val out = targetSubdir.resolve(name)
                    jf.getInputStream(entry).use { inp -> out.outputStream().use { inp.copyTo(it) } }
                }
            }
        }
    }

    /** Sets `$ORIGIN` RPATH via `patchelf` and strips symbols on [destBinary] and `.so` libs in [distDir]. */
    public fun patchLinuxBinaryAndLibs(
        destBinary: File,
        distDir: File,
        exec: ProcessExecutor,
    ) {
        val soFiles =
            listOf(distDir, distDir.resolve("lib")).flatMap { dir ->
                dir.listFiles { f -> f.isFile && f.name.endsWith(".so") }?.toList().orEmpty()
            }
        findExecutableInPath("patchelf")?.let { patchelf ->
            exec.exec(
                listOf(patchelf.absolutePath, "--set-rpath", "\$ORIGIN", destBinary.absolutePath),
                null,
                emptyMap(),
            )
            soFiles.forEach { so ->
                exec.exec(
                    listOf(patchelf.absolutePath, "--set-rpath", "\$ORIGIN", so.absolutePath),
                    null,
                    emptyMap(),
                )
            }
        }
        findExecutableInPath("strip")?.let { strip ->
            soFiles.forEach { so ->
                exec.exec(listOf(strip.absolutePath, "--strip-debug", so.absolutePath), null, emptyMap())
            }
            exec.exec(listOf(strip.absolutePath, destBinary.absolutePath), null, emptyMap())
        }
    }

    private fun copyListedFiles(
        sourceDir: File,
        destDir: File,
        names: List<String>,
    ) {
        for (name in names) {
            val src = sourceDir.resolve(name)
            if (src.isFile) src.copyTo(destDir.resolve(name), overwrite = true)
        }
    }
}
