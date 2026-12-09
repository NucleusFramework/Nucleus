import dev.nucleusframework.gradle.FetchArchiveTask
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType

// PDF documents over PDFium, without UI (pdf-compose draws them), imported from
// NucleusFramework/ComposePdfReader.
//
// One implementation, src/engine (PdfiumEngine), over the generated bindings of :pdfium, for
// every platform: JVM, Android and iOS run it on one background dispatcher (src/directMain); the
// web runs it in a Web Worker, so rendering never blocks the page's only thread. That worker is
// :pdf-worker, a Kotlin/JS executable compiling the same engine, shipped here as
// pdfium_worker.mjs beside pdfium.wasm; js and wasmJs pages talk to it through src/webMain.
// See docs/internals/pdf.md.
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinxSerialization)
    alias(libs.plugins.androidKotlinMultiplatformLibrary)
    alias(libs.plugins.vanniktechMavenPublish)
}

val publishVersion =
    providers
        .environmentVariable("GITHUB_REF")
        .orNull
        ?.removePrefix("refs/tags/v")
        ?: "1.0.0"

/** The bblanchon/pdfium-binaries release :pdfium was generated from. */
val pdfiumVersion =
    providers
        .fileContents(rootProject.layout.projectDirectory.file("pdfium/src/main/native/shared/pdfium.version"))
        .asText
        .map { it.trim() }
val pdfiumBuild = pdfiumVersion.map { it.substringAfterLast('/') }

kotlin {
    // AGP's JdkImageTransform cannot jlink against JDK 25 yet (see examples/cmp-demo).
    jvmToolchain(21)

    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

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

    iosArm64()
    iosSimulatorArm64()

    // Web: its tests need a Chrome, which preMerge does not ask the build machines for: opt in
    // with -PpdfWebE2e=true (karma.config.d/pdfium.js serves the worker and pdfium.wasm).
    val webE2e = providers.gradleProperty("pdfWebE2e").orNull == "true"
    js {
        // ES modules: the worker is a module worker, and the glue's `import` works the same on
        // js and wasmJs.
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
            // JVM, Android and iOS: PdfDocument calls PdfiumEngine (src/engine) on PdfiumDispatcher.
            group("direct") {
                withJvm()
                withCompilations { it.platformType == KotlinPlatformType.androidJvm }
                group("ios")
            }
            // Every target that runs the shared suite (readerTest): all but Android, whose
            // natives need a device.
            group("reader") {
                withJvm()
                group("ios")
                group("web")
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            // The public model types are @Serializable: one shape for the web worker's JSON.
            api(libs.kotlinx.serialization.json)
            implementation(libs.coroutines.core)
        }
        named("directMain") {
            // PdfiumEngine: also compiled by :pdf-worker, for the web worker.
            kotlin.srcDir("src/engine/kotlin")
            dependencies {
                implementation(project(":pdfium"))
            }
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
        jvmTest.dependencies {
            implementation(kotlin("test-junit"))
        }
        androidMain.dependencies {
            implementation(libs.coroutines.android)
        }
        jsTest.dependencies {
            // PdfiumRawWebTest: the raw bindings on the page's own pdfium.wasm.
            implementation(project(":pdfium"))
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
                |// Generated by :pdf:generatePdfiumWeb from bblanchon's pdfium.js. Do not edit.
                |const PDFIUM_JS_SOURCE = ${quoted(lib.resolve("pdfium.js").readText())};
                |
                |export function initPdfium(config) {
                |    return new Promise((resolve, reject) => {
                |        const Module = Object.assign({}, config, {
                |            onRuntimeInitialized() {
                |                // Function pointers PDFium hands over (TimerCallback, a font info's methods) are
                |                // called through the table; the glue keeps its accessor to itself.
                |                Module.getWasmTableEntry = (0, eval)('getWasmTableEntry');
                |                resolve(Module);
                |            },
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
                    "// Generated by :pdf:generatePdfiumWeb from src/webMain/glue/pdfium_glue.mjs.\n" +
                    "internal const val PDFIUM_GLUE_JS: String = ${quoted(glue.asFile.readText())}\n",
            )
        }
    }

/** The Kotlin/JS worker :pdf-worker links (pdfium_worker.mjs). */
val pdfWorker: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies { pdfWorker(project(path = ":pdf-worker", configuration = "pdfWorker")) }

/** Stages :pdf-worker's linked executable as pdfium_worker.mjs, for both web targets' resources. */
val stagePdfWorker =
    tasks.register<Sync>("stagePdfWorker") {
        group = "build"
        description = "Stages the Kotlin/JS PDFium worker as pdfium_worker.mjs"
        from(pdfWorker) {
            include("*.mjs")
            rename { "pdfium_worker.mjs" }
        }
        into(layout.buildDirectory.dir("generated/pdfiumWorker"))
    }

kotlin.sourceSets.named("webMain") { resources.srcDir(stagePdfWorker) }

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

tasks.named<Test>("jvmTest") {
    useJUnit()
    // Torture replay and scale: -PpdfSeed=<seed> -PpdfIterations=<n> (docs/internals/pdf.md).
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
    // Benchmark (PdfBenchmarkTest): -PpdfBench=<file.pdf|fixture> [-PpdfBenchRounds=n] [-PpdfBenchJfr=<out.jfr>].
    systemProperty("nucleus.pdf.bench", providers.gradleProperty("pdfBench").orNull ?: "")
    systemProperty("nucleus.pdf.bench.rounds", providers.gradleProperty("pdfBenchRounds").orNull ?: "")
    providers.gradleProperty("pdfBenchJfr").orNull?.let {
        jvmArgs("-XX:StartFlightRecording=filename=$it,settings=profile")
    }
    maxHeapSize = "2g"
}

mavenPublishing {
    coordinates("dev.nucleusframework", "nucleus.pdf", publishVersion)

    pom {
        name.set("Nucleus PDF")
        description.set(
            "PDF documents over PDFium for Kotlin Multiplatform, without UI: rendering, text, text " +
                "geometry and links on desktop (JVM), Android, iOS and the web (wasm in a Web Worker).",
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
