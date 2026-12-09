import org.jetbrains.kotlin.gradle.targets.js.ir.KotlinJsIrLink

// The Web Worker behind every web PdfDocument of :pdf, not published on its own: a Kotlin/JS
// executable compiling :pdf's PdfiumEngine (src/engine, and the plain data types of its
// commonMain) over :pdfium's js bindings, so the web runs the same code as JVM, Android and iOS.
// :pdf ships the linked file as pdfium_worker.mjs. A module of its own because :pdf cannot embed
// its own linked executable (its resources would depend on its own link). See docs/internals/pdf.md.
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinxSerialization)
}

val pdf = rootProject.layout.projectDirectory.dir("pdf/src")

kotlin {
    js {
        useEsModules()
        browser()
        binaries.executable()
        // One self-contained .mjs file.
        compilerOptions { freeCompilerArgs.add("-Xir-per-module=false") }
    }

    sourceSets {
        jsMain {
            kotlin.srcDir(pdf.dir("engine/kotlin"))
            kotlin.srcDir(pdf.dir("commonMain/kotlin"))
            // The expect declarations of :pdf's API, whose actuals the worker does not need.
            kotlin.exclude("**/dev/nucleusframework/pdf/PdfDocument.kt")
            dependencies {
                implementation(project(":pdfium"))
                implementation(libs.kotlinx.serialization.json)
            }
        }
    }
}

val link = tasks.named<KotlinJsIrLink>("compileProductionExecutableKotlinJs")

/** pdfium_worker.mjs's source for :pdf (the linked executable's directory). */
configurations.create("pdfWorker") {
    isCanBeConsumed = true
    isCanBeResolved = false
    outgoing.artifact(link.flatMap { it.destinationDirectory }) { builtBy(link) }
}
