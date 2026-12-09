import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType

// Compose Multiplatform PDF reader, imported from NucleusFramework/ComposePdfReader, over :pdf
// (the document API, no UI). Only the bitmap a page is drawn into is platform code here: Skia on
// JVM + iOS and android.graphics.Bitmap on Android, written in place by PDFium
// (PdfDocument.renderPageInto); on the web the worker's pixels go straight into Skia's memory.
// See docs/internals/pdf.md.
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKotlinMultiplatformLibrary)
    alias(libs.plugins.kotlinComposePlugin)
    alias(libs.plugins.jetbrainsCompose)
    alias(libs.plugins.vanniktechMavenPublish)
}

val publishVersion =
    providers
        .environmentVariable("GITHUB_REF")
        .orNull
        ?.removePrefix("refs/tags/v")
        ?: "1.0.0"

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
        namespace = "dev.nucleusframework.pdf.compose"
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
    // with -PpdfWebE2e=true (karma.config.d/pdfium.js serves :pdf's worker and pdfium.wasm).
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
            // JVM, Android and iOS: PDFium draws into the bitmap itself (renderPageInto).
            group("direct") {
                withCompilations { it.platformType == KotlinPlatformType.androidJvm }
                // JVM and iOS: Skia bitmaps.
                group("skia") {
                    withJvm()
                    group("ios")
                }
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
            api(project(":pdf"))
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(libs.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
        jvmTest.dependencies {
            implementation(kotlin("test-junit"))
            implementation(compose.desktop.currentOs)
        }
        androidMain.dependencies {
            implementation(libs.coroutines.android)
            // AndroidBitmapPixels (AndroidBitmap_lockPixels), in :pdfium's Android natives.
            implementation(project(":pdfium"))
        }
        webMain.dependencies {
            implementation(libs.kotlinx.browser)
        }
    }
}

// The web tests are disabled by default (no browser on the build machines), so there is no executable
// to bundle Skiko with: the Compose plugin's guard for that setup does not apply.
tasks
    .matching {
        it.name == "checkComposeUiTestConfigurationForWasmJs" ||
            it.name == "checkComposeUiTestConfigurationForJs"
    }.configureEach { enabled = false }

mavenPublishing {
    coordinates("dev.nucleusframework", "nucleus.pdf-compose", publishVersion)

    pom {
        name.set("Nucleus PDF Compose")
        description.set(
            "Compose Multiplatform PDF reader over nucleus.pdf: pages, text selection, links and " +
                "thumbnails on desktop (JVM), Android, iOS and the web.",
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

// The data classes of :pdf (PageLinks, PageTextLayout, …) are immutable but come from a module
// without the Compose compiler: declared stable here so pages holding them skip recomposition.
composeCompiler {
    stabilityConfigurationFiles.add(layout.projectDirectory.file("compose-stability.conf"))
}

// Kotlin/JS copies no dependency's resources into a test bundle: the browser tests take :pdf's
// worker, its runtime and pdfium.wasm from :pdf's build (karma.config.d/pdfium.js serves them).
val pdfWebFiles = project(":pdf").layout.buildDirectory
kotlin.sourceSets.named("webTest") {
    resources.srcDir(pdfWebFiles.dir("generated/pdfiumWeb/resources"))
    resources.srcDir(pdfWebFiles.dir("generated/pdfiumWorker"))
}
tasks
    .matching { it.name == "jsTestProcessResources" || it.name == "wasmJsTestProcessResources" }
    .configureEach { dependsOn(":pdf:generatePdfiumWeb", ":pdf:stagePdfWorker") }

tasks.named<Test>("jvmTest") {
    // Reader benchmark (PdfReaderBenchmarkTest): -PpdfBench=<file.pdf> [-PpdfBenchJfr=<out.jfr>].
    systemProperty("nucleus.pdf.bench", providers.gradleProperty("pdfBench").orNull ?: "")
    providers.gradleProperty("pdfBenchJfr").orNull?.let {
        jvmArgs("-XX:StartFlightRecording=filename=$it,settings=profile")
    }
}
