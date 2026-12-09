@file:Suppress("TooManyFunctions")

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.internal.files.copyTree
import dev.nucleusframework.desktop.application.internal.files.skikoLibraryFileName
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.findExecutableInPath
import dev.nucleusframework.packaging.NucleusLogger
import dev.nucleusframework.packaging.ProcessExecutor
import java.io.File
import java.util.jar.JarFile

private const val WINDOWS_VERSION_COMPONENTS = 4

/**
 * Shared GraalVM Native Image runtime staging constants and helpers (AWT companion libraries,
 * Skiko/ICU extraction, C stubs, Windows resource compilation, Linux ELF RPATH/strip, and Windows
 * C runtime DLL bundling) used by `:plugin` and `:cli`.
 */
internal object CoreGraalvmPackaging {
    /** Default JVM/native-image flags injected when launching or compiling a GraalVM desktop app. */
    val GRAALVM_DEFAULT_JVM_ARGS: List<String> = defaultDesktopJvmArgs(includeNativeAccess = false)

    /** AWT/Java2D shared libraries copied beside the Linux native image binary. */
    val LINUX_AWT_LIBS: List<String> =
        listOf(
            "libawt.so",
            "libawt_headless.so",
            "libawt_xawt.so",
            "libfontmanager.so",
            "libfreetype.so",
            "libjava.so",
            "libjavajpeg.so",
            "libjsound.so",
            "liblcms.so",
            "libmlib_image.so",
        )

    /** AWT/Java2D dynamic libraries copied into `Contents/MacOS/` inside the macOS `.app` bundle. */
    val MACOS_AWT_DYLIBS: List<String> =
        listOf(
            "libawt.dylib",
            "libawt_lwawt.dylib",
            "libfontmanager.dylib",
            "libfreetype.dylib",
            "libjava.dylib",
            "libjavajpeg.dylib",
            "libjsound.dylib",
            "liblcms.dylib",
            "libmlib_image.dylib",
            "libosxapp.dylib",
        )

    /** AWT/Java2D DLLs copied beside the Windows native image `.exe`. */
    val WINDOWS_AWT_DLLS: List<String> =
        listOf(
            "awt.dll",
            "java.dll",
            "javajpeg.dll",
            "jsound.dll",
            "fontmanager.dll",
            "freetype.dll",
            "lcms.dll",
            "mlib_image.dll",
            "javaaccessbridge.dll",
            // javaaccessbridge.dll imports jawt.dll, which Windows resolves from the executable's
            // directory: without it AWT dies at startup.
            "jawt.dll",
        )

    /** native-image's `libjava` / `libjvm` shims, per OS, preferred over the JDK libraries of the same name. */
    private fun nativeImageJdkShims(os: OS): List<String> =
        when (os) {
            OS.Linux -> listOf("libjava.so", "libjvm.so")
            OS.MacOS -> listOf("libjava.dylib", "libjvm.dylib")
            OS.Windows -> listOf("java.dll", "jvm.dll")
        }

    /**
     * Copies platform AWT/JVM/fontconfig companion libraries from [graalHome] into [distDir].
     *
     * When [nativeImageOutputDir] (the directory native-image compiled the executable into) holds
     * native-image's own `libjava` / `libjvm` shims, they replace the JDK libraries of the same name.
     * The JDK's AWT libraries link against `libjava` and `libjvm`; the shims (tens of KB) export
     * exactly the JNU / JNI / `JVM_IsStaticallyLinked` entry points those libraries import and
     * forward them to the image's static copies, whereas the JDK's full `libjava` imports ~150
     * `JVM_*` symbols and drags in the whole HotSpot `libjvm` (15–20 MB) a native image never runs.
     * A toolchain that writes no shim keeps the JDK library.
     */
    fun copyGuiCompanionLibs(
        graalHome: File,
        distDir: File,
        os: OS = currentOS,
        nativeImageOutputDir: File? = null,
    ) {
        when (os) {
            OS.Linux -> copyLinuxCompanionLibs(graalHome, distDir)
            OS.MacOS -> copyMacCompanionLibs(graalHome, distDir)
            OS.Windows -> copyWindowsCompanionLibs(graalHome, distDir)
        }
        if (nativeImageOutputDir != null) {
            copyListedFiles(nativeImageOutputDir, distDir, nativeImageJdkShims(os))
        }
    }

    private fun copyLinuxCompanionLibs(
        graalHome: File,
        distDir: File,
    ) {
        val libDir = graalHome.resolve("lib")
        copyListedFiles(libDir, distDir, LINUX_AWT_LIBS)
        libDir.resolve("server/libjvm.so").takeIf { it.isFile }?.copyTo(distDir.resolve("libjvm.so"), overwrite = true)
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
    }

    private fun copyWindowsCompanionLibs(
        graalHome: File,
        distDir: File,
    ) {
        val binDir = graalHome.resolve("bin")
        copyListedFiles(binDir, distDir, WINDOWS_AWT_DLLS)
        binDir.resolve("server/jvm.dll").takeIf { it.isFile }?.copyTo(distDir.resolve("jvm.dll"), overwrite = true)
        graalHome.resolve("lib/fontconfig.bfc").takeIf { it.isFile }?.copyTo(
            distDir.resolve("lib/fontconfig.bfc").apply { parentFile?.mkdirs() },
            overwrite = true,
        )
    }

    /** Extracts Skiko native library (and `icudtl.dat` on Windows) from [uberJar] into [distDir]`/lib` or `bin`. */
    fun extractSkikoAndIcuForGraalvm(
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

    /**
     * Sets `$ORIGIN` RPATH via `patchelf` and strips symbols on [destBinary] and top-level
     * `.so` companion libraries in [distDir].
     */
    fun patchLinuxBinaryAndLibs(
        destBinary: File,
        distDir: File,
        exec: ProcessExecutor,
    ) {
        val soFiles =
            distDir
                .listFiles { f -> f.isFile && f.name.endsWith(".so") }
                ?.sortedBy { it.name }
                .orEmpty()
        findExecutableInPath("patchelf")?.let { patchelf ->
            execChecked(
                exec,
                listOf(patchelf.absolutePath, "--set-rpath", "\$ORIGIN", destBinary.absolutePath),
                "patchelf",
            )
            soFiles.forEach { so ->
                execChecked(
                    exec,
                    listOf(patchelf.absolutePath, "--set-rpath", "\$ORIGIN", so.absolutePath),
                    "patchelf",
                )
            }
        }
        findExecutableInPath("strip")?.let { strip ->
            soFiles.forEach { so ->
                execChecked(exec, listOf(strip.absolutePath, "--strip-debug", so.absolutePath), "strip")
            }
            execChecked(exec, listOf(strip.absolutePath, destBinary.absolutePath), "strip")
        }
    }

    /**
     * Compiles the macOS C stub object file ([outputObjFile]) for flat-namespace AWT dylib symbols
     * and bundled `libjava.dylib` platform encoding initialization.
     */
    internal fun compileMacOsStubs(
        cStubsSrc: File?,
        outputObjFile: File,
        workDir: File,
        exec: ProcessExecutor,
    ): File {
        val srcFile =
            cStubsSrc ?: workDir.resolve("cursor_stub.c").also { stub ->
                stub.parentFile?.mkdirs()
                stub.writeText(DEFAULT_MACOS_STUB_C)
            }
        outputObjFile.parentFile?.mkdirs()
        val clang = findExecutableInPath("clang")?.absolutePath ?: "clang"
        val res =
            exec.exec(
                listOf(clang, "-c", srcFile.absolutePath, "-o", outputObjFile.absolutePath),
                null,
                emptyMap(),
            )
        check(res.succeeded) { "clang failed compiling $srcFile (exit ${res.exitCode}): ${res.output.trim()}" }
        return outputObjFile
    }

    /**
     * Generates the Windows fusion manifest (`dpiaware.manifest`) + UTF-8 `icon.rc` and compiles it
     * to [outputResFile] via `rc.exe`.
     */
    @Suppress("LongParameterList")
    internal fun compileWindowsResources(
        iconFile: File?,
        packageVersion: String,
        packageName: String,
        displayName: String,
        copyright: String,
        imageName: String,
        outputResFile: File,
        workDir: File,
        targetArch: Arch,
        exec: ProcessExecutor,
    ): File {
        workDir.mkdirs()
        outputResFile.parentFile?.mkdirs()

        val effectiveIcon =
            iconFile?.takeIf { it.isFile }
                ?: NucleusBundledResources.extractTo(
                    NucleusBundledResources.DEFAULT_ICON_WINDOWS,
                    workDir.resolve("default-icon-windows.ico"),
                )

        val versionParts = packageVersion.withoutSemVerSuffix().split(".").map { it.toIntOrNull() ?: 0 }
        val numericVersion =
            List(WINDOWS_VERSION_COMPONENTS) { index -> versionParts.getOrElse(index) { 0 } }
                .joinToString(",")

        val manifestFile = workDir.resolve("dpiaware.manifest")
        manifestFile.writeText(WINDOWS_DPI_MANIFEST)

        val rcFile = workDir.resolve("icon.rc")
        rcFile.writeText(
            buildString {
                appendLine("#pragma code_page(65001)")
                appendLine()
                appendLine("1 ICON \"${effectiveIcon.absolutePath.replace("\\", "\\\\")}\"")
                appendLine()
                appendLine("1 24 \"${manifestFile.absolutePath.replace("\\", "\\\\")}\"")
                appendLine()
                appendLine("1 VERSIONINFO")
                appendLine("FILEVERSION $numericVersion")
                appendLine("PRODUCTVERSION $numericVersion")
                appendLine("BEGIN")
                appendLine("  BLOCK \"StringFileInfo\"")
                appendLine("  BEGIN")
                appendLine("    BLOCK \"040904B0\"")
                appendLine("    BEGIN")
                appendLine("      VALUE \"FileDescription\", \"$displayName\"")
                appendLine("      VALUE \"FileVersion\", \"$packageVersion\"")
                appendLine("      VALUE \"InternalName\", \"$packageName\"")
                appendLine("      VALUE \"LegalCopyright\", \"$copyright\"")
                appendLine("      VALUE \"OriginalFilename\", \"$imageName.exe\"")
                appendLine("      VALUE \"ProductName\", \"$displayName\"")
                appendLine("      VALUE \"ProductVersion\", \"$packageVersion\"")
                appendLine("    END")
                appendLine("  END")
                appendLine("  BLOCK \"VarFileInfo\"")
                appendLine("  BEGIN")
                appendLine("    VALUE \"Translation\", 0x0409, 0x04B0")
                appendLine("  END")
                appendLine("END")
            },
        )

        val rcExe =
            WindowsKitsLocator.locateRc(targetArch.id)
                ?: error("Could not locate rc.exe from Windows SDK. Ensure Windows SDK is installed.")
        val res =
            exec.exec(
                listOf(rcExe.absolutePath, "/fo", outputResFile.absolutePath, rcFile.absolutePath),
                null,
                emptyMap(),
            )
        check(res.succeeded) { "rc.exe failed with exit code ${res.exitCode}: ${res.output.trim()}" }
        return outputResFile
    }

    /**
     * Copies MSVC C/C++ runtime DLLs next to the Windows native executable, keeping the first source
     * directory that provides each DLL and warning about any missing ones.
     */
    @Suppress("LongParameterList")
    internal fun bundleWindowsCRuntime(
        dlls: List<String>,
        sourceDir: File?,
        graalHome: File,
        outputDir: File,
        archId: String,
        logger: NucleusLogger,
    ) {
        if (dlls.isEmpty()) return
        val graalBin = graalHome.resolve("bin")
        val sourceDirs =
            if (sourceDir != null) {
                listOf(sourceDir)
            } else {
                listOfNotNull(MsvcRedistLocator.locateCrtDir(archId), graalBin)
            }
        for (dll in dlls) {
            val found =
                sourceDirs.firstNotNullOfOrNull { dir ->
                    if (!dir.isDirectory) {
                        null
                    } else {
                        dir.resolve(dll).takeIf { it.isFile }
                            ?: dir.listFiles()?.firstOrNull { it.isFile && it.name.equals(dll, ignoreCase = true) }
                    }
                }
            if (found != null) {
                found.copyTo(outputDir.resolve(found.name), overwrite = true)
            }
        }
        val present = outputDir.list()?.map { it.lowercase() }?.toSet().orEmpty()
        val missing = dlls.filterNot { it.lowercase() in present }
        if (missing.isNotEmpty()) {
            logger.warn(
                "[graalvm] C runtime DLLs not found in ${sourceDirs.joinToString()}: " +
                    "${missing.joinToString()}. The app may fail to start with a " +
                    "\"DLL not found\" error on machines without the Visual C++ " +
                    "Redistributable. Point graalvm.windows.sourceDir at a directory " +
                    "that contains them (e.g. the MSVC redistributable folder).",
            )
        }
    }

    internal fun stageAppResourcesLayered(
        sourceDir: File,
        targetDir: File,
        os: OS,
        arch: Arch,
    ) {
        val layerNames = listOf("common", os.id, "${os.id}-${arch.id}")
        val hasLayers = layerNames.any { sourceDir.resolve(it).isDirectory }
        if (hasLayers) {
            for (layer in layerNames) {
                val layerDir = sourceDir.resolve(layer)
                if (layerDir.isDirectory) copyTree(layerDir, targetDir)
            }
        } else {
            copyTree(sourceDir, targetDir)
        }
    }

    private fun execChecked(
        exec: ProcessExecutor,
        command: List<String>,
        toolLabel: String,
    ) {
        val res = exec.exec(command, null, emptyMap())
        check(res.succeeded) { "$toolLabel failed (exit ${res.exitCode}): ${res.output.trim()}" }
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

    private val DEFAULT_MACOS_STUB_C =
        """
        /* Stub for the removed java.awt.Cursor.finalizeImpl() native method.
           libawt.dylib was compiled with -flat_namespace and references this symbol.
           A no-op stub exports the symbol so dyld can satisfy the reference at load time. */
        void Java_java_awt_Cursor_finalizeImpl(void) {}

        /* Initialize the JDK platform ("JNU") encoding on the *bundled* libjava.dylib.
           Oracle GraalVM's native image links its own static libjava, but the bundled
           AWT dylibs (libawt/libfontmanager) load @rpath/libjava.dylib — a separate
           copy whose C `fastEncoding` global is never initialized, so the first AWT
           JNI_OnLoad C->Java string conversion aborts with "platform encoding not
           initialized". We dlopen the *same* bundled dylib (dyld shares it by path
           with the one the AWT libs load) and call its exported InitializeEncoding,
           using the JNIEnv passed from SubstrateVM. Compiled into the image and linked
           via -H:NativeLinkerOption; invoked from PlatformEncodingInitializer. */
        #include <dlfcn.h>
        typedef void (*nucleus_init_enc_t)(void *env, const char *name);
        void nucleus_init_platform_encoding(void *env) {
            nucleus_init_enc_t fn = (nucleus_init_enc_t) dlsym(RTLD_DEFAULT, "InitializeEncoding");
            if (!fn) {
                void *h = dlopen("@executable_path/libjava.dylib", RTLD_GLOBAL | RTLD_NOW);
                if (h) fn = (nucleus_init_enc_t) dlsym(h, "InitializeEncoding");
            }
            if (fn) fn(env, "UTF-8");
        }
        """.trimIndent()

    private val WINDOWS_DPI_MANIFEST =
        """
        |<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        |<assembly xmlns="urn:schemas-microsoft-com:asm.v1" manifestVersion="1.0"
        |          xmlns:asmv3="urn:schemas-microsoft-com:asm.v3">
        |  <asmv3:application>
        |    <asmv3:windowsSettings>
        |      <dpiAware xmlns="http://schemas.microsoft.com/SMI/2005/WindowsSettings">true/PM</dpiAware>
        |      <dpiAwareness xmlns="http://schemas.microsoft.com/SMI/2016/WindowsSettings">PerMonitorV2,PerMonitor</dpiAwareness>
        |      <activeCodePage xmlns="http://schemas.microsoft.com/SMI/2019/WindowsSettings">UTF-8</activeCodePage>
        |      <longPathAware xmlns="http://schemas.microsoft.com/SMI/2016/WindowsSettings">true</longPathAware>
        |    </asmv3:windowsSettings>
        |  </asmv3:application>
        |</assembly>
        """.trimMargin()
}
