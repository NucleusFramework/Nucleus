import dev.nucleusframework.gradle.FetchArchiveTask
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

// Compose Multiplatform PDF reader over PDFium, imported from NucleusFramework/ComposePdfReader.
//
// JVM, Android and iOS share ONE document implementation (src/pdfiumMain) over the NucleusPdf
// C API (src/main/native/shared), the filament-kmp / skiko model: its `external fun`s reach C
// through JNI forwarders on JVM + Android (src/jniMain) and through @SymbolName on iOS. Only the
// bitmap PDFium draws into differs (Skia on JVM + iOS, android.graphics.Bitmap on Android).
// The web keeps its own backend: pdfium.wasm in a Web Worker, so rendering never blocks the
// page's only thread (src/webMain). See docs/internals/pdf-reader.md.
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKotlinMultiplatformLibrary)
    alias(libs.plugins.kotlinComposePlugin)
    alias(libs.plugins.jetbrainsCompose)
    id("nucleus.native-module")
    alias(libs.plugins.vanniktechMavenPublish)
}

val publishVersion =
    providers
        .environmentVariable("GITHUB_REF")
        .orNull
        ?.removePrefix("refs/tags/v")
        ?: "1.0.0"

/** The bblanchon/pdfium-binaries release every platform uses (also read by the native scripts). */
val pdfiumVersion =
    providers
        .fileContents(layout.projectDirectory.file("src/main/native/shared/pdfium.version"))
        .asText
        .map { it.trim() }
val pdfiumBuild = pdfiumVersion.map { it.substringAfterLast('/') }

kotlin {
    // AGP's JdkImageTransform cannot jlink against JDK 25 yet (see examples/cmp-demo).
    jvmToolchain(21)

    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }
    // The iOS externals bind through @SymbolName, which needs this opt-in wherever they are
    // declared or called, intermediate source sets included (as in skiko; KT-46649).
    sourceSets.all { languageSettings.optIn("kotlin.native.SymbolNameIsInternal") }

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    android {
        namespace = "dev.nucleusframework.pdf"
        compileSdk = 37
        minSdk = 24
        withHostTest {}
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    listOf(iosArm64(), iosSimulatorArm64()).forEach { it.linkNucleusPdf() }

    // Web: its tests need a Chrome, which preMerge does not ask the build machines for: opt in
    // with -PpdfWebE2e=true (karma.config.d/pdfium.js serves the worker and pdfium.wasm).
    val webE2e = providers.gradleProperty("pdfWebE2e").orNull == "true"
    js {
        // ES modules so the glue's `import` works the same on js and wasmJs.
        useEsModules()
        browser {
            testTask {
                enabled = webE2e
                useKarma { useChromeHeadless() }
            }
        }
    }

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser {
            testTask {
                enabled = webE2e
                useKarma { useChromeHeadless() }
            }
        }
        compilerOptions { optIn.add("kotlin.js.ExperimentalWasmJsInterop") }
    }

    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            // The PDFium-backed platforms: one PdfDocument over the NucleusPdf C API.
            group("pdfium") {
                // JVM and Android reach C through the same JNI forwarders.
                group("jni") {
                    withJvm()
                    withCompilations { it.platformType == KotlinPlatformType.androidJvm }
                }
                // JVM and iOS: PDFium draws into Skia bitmaps.
                group("skia") {
                    withJvm()
                    group("ios")
                }
            }
            // Every target that runs the shared suite (readerTest) on the same internal
            // PdfDocument contract: all but Android, whose natives need a device.
            group("reader") {
                withJvm()
                group("ios")
                group("web")
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(libs.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
        jvmMain {
            resources.srcDir("src/main/resources")
            dependencies {
                implementation(project(":core-runtime"))
            }
        }
        jvmTest.dependencies {
            implementation(kotlin("test-junit"))
            implementation(compose.desktop.currentOs)
        }
        androidMain.dependencies {
            implementation(libs.coroutines.android)
            // libnucleus_pdf.so + libpdfium.so per ABI: AGP's multiplatform library plugin
            // packages no native code, so they ship in a plain Android library.
            implementation(project(":pdf-reader-android"))
        }
        webMain {
            resources.srcDir(layout.buildDirectory.dir("generated/pdfiumWeb/resources"))
            kotlin.srcDir(layout.buildDirectory.dir("generated/pdfiumWeb/kotlin"))
            dependencies {
                implementation(libs.kotlinx.browser)
            }
        }
    }
}

nucleusNative {
    macos("nucleus_pdf", "Compiles the NucleusPdf JNI library into macOS dylibs (arm64 + x64), beside libpdfium")
    linux("nucleus_pdf", "Compiles the NucleusPdf JNI library into the host Linux shared library, beside libpdfium")
    windows("nucleus_pdf", "Compiles the NucleusPdf JNI library into Windows DLLs (x64 + ARM64), beside pdfium.dll")
}

// ---------- iOS: NucleusPdf + PDFium static libraries packed into the klib ----------

/**
 * Compiles the NucleusPdf C API for both iOS targets and stages it next to PDFium's static
 * archive (NucleusFramework/pdfium-binaries publishes the `build_type=static` build bblanchon
 * does not), under build/pdfium-ios/<konan target>/.
 */
val buildNativeIos =
    tasks.register<Exec>("buildNativeIos") {
        group = "build"
        description = "Compiles the NucleusPdf C API into iOS static libraries, beside PDFium's"
        val script = layout.projectDirectory.file("src/main/native/ios/build.sh")
        val output = layout.buildDirectory.dir("pdfium-ios")
        inputs.files(
            fileTree("src/main/native") { include("ios/**", "shared/*.c", "shared/*.h", "shared/pdfium.version") },
        )
        outputs.dir(output)
        onlyIf("iOS libraries build on macOS") { System.getProperty("os.name").startsWith("Mac") }
        commandLine("bash", script.asFile.absolutePath, output.get().asFile.absolutePath)
    }

/**
 * A header-less cinterop: the common externals link by @SymbolName, so it only packs the two
 * archives into the klib (consumers link nothing themselves) and carries the linker options.
 */
fun KotlinNativeTarget.linkNucleusPdf() {
    val libDir = layout.buildDirectory.dir("pdfium-ios/${konanTarget.name}")
    val defFile = layout.buildDirectory.file("cinterop/$name/nucleuspdf.def")
    val writeDef =
        tasks.register("cinteropDefNucleusPdf${name.replaceFirstChar(Char::uppercaseChar)}") {
            val text =
                listOf(
                    "staticLibraries = libnucleus_pdf.a libpdfium.a",
                    "libraryPaths = ${libDir.get().asFile.path}",
                    // PDFium needs CoreGraphics / CoreFoundation and the C++ runtime.
                    "linkerOpts = -framework CoreGraphics -framework Foundation -lc++",
                ).joinToString("\n", postfix = "\n")
            inputs.property("text", text)
            outputs.file(defFile)
            doLast { defFile.get().asFile.writeText(text) }
        }
    compilations.getByName("main").cinterops.create("nucleuspdf") {
        definitionFile.set(defFile)
        tasks.named(interopProcessingTaskName) {
            dependsOn(writeDef, buildNativeIos)
            // The klib embeds the archives: rebuilt archives must re-run cinterop.
            inputs.dir(libDir).withPropertyName("nucleusPdfArchives")
        }
    }
}

// ---------- Web: pdfium.wasm + the worker glue ----------

val fetchPdfiumWasm =
    tasks.register<FetchArchiveTask>("fetchPdfiumWasm") {
        url.set(
            pdfiumVersion.map { "https://github.com/bblanchon/pdfium-binaries/releases/download/$it/pdfium-wasm.tgz" },
        )
        outputDir.set(layout.buildDirectory.dir(pdfiumBuild.map { "pdfium/$it/pdfium-wasm" }))
    }

/**
 * Stages pdfium.wasm, wraps bblanchon's emscripten glue (a classic script expecting a global
 * `Module`) into the ES module the worker imports (pdfium_runtime.mjs), and embeds
 * pdfium_glue.mjs as a Kotlin string the web targets eval, so no consumer webpack setup has to
 * resolve a relative import inside a klib.
 */
val generatePdfiumWeb =
    tasks.register("generatePdfiumWeb") {
        group = "build"
        description = "Stages pdfium.wasm and generates the web worker runtime and glue"
        val wasmDir = fetchPdfiumWasm.flatMap { it.outputDir }
        val glue = layout.projectDirectory.file("src/webMain/glue/pdfium_glue.mjs")
        val resourcesOut = layout.buildDirectory.dir("generated/pdfiumWeb/resources")
        val kotlinOut = layout.buildDirectory.dir("generated/pdfiumWeb/kotlin")
        inputs.dir(wasmDir)
        inputs.file(glue)
        outputs.dir(resourcesOut)
        outputs.dir(kotlinOut)
        doLast {
            // Escapes text as a double-quoted JavaScript / Kotlin string literal. Local, not a script
            // function: the configuration cache cannot serialize script references.
            fun quoted(text: String): String =
                buildString(text.length + 64) {
                    append('"')
                    for (c in text) {
                        when (c) {
                            '\\' -> append("\\\\")
                            '"' -> append("\\\"")
                            '$' -> append("\\u0024")
                            '\n' -> append("\\n")
                            '\r' -> append("\\r")
                            '\t' -> append("\\t")
                            '\u2028' -> append("\\u2028")
                            '\u2029' -> append("\\u2029")
                            in '\u0000'..'\u001F' -> append("\\u").append(c.code.toString(16).padStart(4, '0'))
                            else -> append(c)
                        }
                    }
                    append('"')
                }

            val lib = wasmDir.get().asFile.resolve("lib")
            val resources =
                resourcesOut.get().asFile.apply {
                    deleteRecursively()
                    mkdirs()
                }
            lib.resolve("pdfium.wasm").copyTo(resources.resolve("pdfium.wasm"), overwrite = true)
            resources.resolve("pdfium_runtime.mjs").writeText(
                """
                |// Generated by :pdf-reader:generatePdfiumWeb from bblanchon's pdfium.js. Do not edit.
                |const PDFIUM_JS_SOURCE = ${quoted(lib.resolve("pdfium.js").readText())};
                |
                |export function initPdfium(config) {
                |    return new Promise((resolve, reject) => {
                |        const Module = Object.assign({}, config, {
                |            onRuntimeInitialized() { resolve(Module); },
                |            onAbort(reason) { reject(new Error('pdfium aborted: ' + reason)); },
                |        });
                |        globalThis.Module = Module;
                |        (0, eval)(PDFIUM_JS_SOURCE);
                |    });
                |}
                |
                """.trimMargin(),
            )
            val kotlinFile = kotlinOut.get().asFile.resolve("dev/nucleusframework/pdf/PdfiumGlueSource.kt")
            kotlinFile.parentFile.mkdirs()
            kotlinFile.writeText(
                "package dev.nucleusframework.pdf\n\n" +
                    "// Generated by :pdf-reader:generatePdfiumWeb from src/webMain/glue/pdfium_glue.mjs.\n" +
                    "internal const val PDFIUM_GLUE_JS: String = ${quoted(glue.asFile.readText())}\n",
            )
        }
    }

tasks
    .matching {
        it.name in
            setOf(
                "jsProcessResources",
                "wasmJsProcessResources",
                "metadataWebMainProcessResources",
                "jsSourcesJar",
                "wasmJsSourcesJar",
                "sourcesJar",
            ) ||
            it.name.startsWith("compileKotlinJs") ||
            it.name.startsWith("compileKotlinWasmJs") ||
            it.name == "compileWebMainKotlinMetadata" ||
            // detekt / ktlint read the generated Kotlin source dir of webMain too.
            it.name.contains("WebMainSourceSet")
    }.configureEach { dependsOn(generatePdfiumWeb) }

// The web tests are disabled (no browser on the build machines), so there is no executable
// to bundle Skiko with: the Compose plugin's guard for that setup does not apply.
tasks
    .matching {
        it.name == "checkComposeUiTestConfigurationForWasmJs" ||
            it.name == "checkComposeUiTestConfigurationForJs"
    }.configureEach { enabled = false }

tasks.named<Test>("jvmTest") {
    useJUnit()
    // Torture replay and scale: -PpdfSeed=<seed> -PpdfIterations=<n> (docs/internals/pdf-reader.md).
    systemProperty("nucleus.pdf.torture.seed", providers.gradleProperty("pdfSeed").orNull ?: "")
    systemProperty("nucleus.pdf.torture.iterations", providers.gradleProperty("pdfIterations").orNull ?: "")
    systemProperty("nucleus.pdf.torture.replay", providers.gradleProperty("pdfReplay").orNull ?: "")
    systemProperty(
        "nucleus.pdf.torture.dir",
        layout.buildDirectory
            .dir("torture")
            .get()
            .asFile.absolutePath,
    )
    maxHeapSize = "2g"
}

// The JAR ships PDFium's binaries, so it carries their notices (THIRD_PARTY_NOTICES.md §11):
// PDFium's BSD-3-Clause license and those of the libraries built into it.
tasks.named<Jar>("jvmJar") {
    metaInf {
        from(rootProject.file("THIRD_PARTY_NOTICES.md"))
        from(rootProject.file("licenses/pdfium")) { into("licenses/pdfium") }
    }
}

mavenPublishing {
    coordinates("dev.nucleusframework", "nucleus.pdf-reader", publishVersion)

    pom {
        name.set("Nucleus PDF Reader")
        description.set(
            "Compose Multiplatform PDF reader over PDFium: rendering, text selection, links and " +
                "thumbnails on desktop (JVM), Android, iOS and the web (wasm in a Web Worker).",
        )
        url.set("https://github.com/NucleusFramework/Nucleus")

        licenses {
            license {
                name.set("MIT License")
                url.set("https://opensource.org/licenses/MIT")
            }
        }

        developers {
            developer {
                id.set("nucleusframework")
                name.set("NucleusFramework")
                url.set("https://github.com/NucleusFramework")
            }
        }

        scm {
            url.set("https://github.com/NucleusFramework/Nucleus")
            connection.set("scm:git:git://github.com/NucleusFramework/Nucleus.git")
            developerConnection.set("scm:git:ssh://git@github.com/NucleusFramework/Nucleus.git")
        }
    }

    publishToMavenCentral()
    if (project.hasProperty("signingInMemoryKey")) {
        signAllPublications()
    }
}
