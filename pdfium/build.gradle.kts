import dev.nucleusframework.gradle.FetchArchiveTask
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

// PDFium's C API, every function of it, generated from its headers by generator/generate.py
// (./gradlew :pdfium:generatePdfiumBindings after a pdfium.version bump; the output is
// committed): `expect fun`s in src/commonMain/generated, reached through a JNI forwarder per
// function on JVM + Android, through @SymbolName on iOS and through pdfium.wasm's exports on js.
// Pointers are Longs; PdfiumMemory is the native memory for buffers and out-parameters.
// See docs/internals/pdf.md.
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKotlinMultiplatformLibrary)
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
    // declared, intermediate source sets included (as in skiko; KT-46649).
    sourceSets.all { languageSettings.optIn("kotlin.native.SymbolNameIsInternal") }

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    android {
        namespace = "dev.nucleusframework.pdfium"
        compileSdk = 37
        minSdk = 24
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    listOf(iosArm64(), iosSimulatorArm64()).forEach { it.linkPdfium() }

    // pdfium.wasm is synchronous: `pdf` calls these from its Web Worker. No browser test here.
    js {
        browser()
    }

    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            // The platforms that call C directly: one `external fun` per function.
            group("direct") {
                // JVM and Android through the same JNI forwarders.
                group("jni") {
                    withJvm()
                    withCompilations { it.platformType == KotlinPlatformType.androidJvm }
                }
                group("ios")
            }
        }
    }

    sourceSets {
        commonMain { kotlin.srcDir("src/commonMain/generated") }
        named("directMain") { kotlin.srcDir("src/directMain/generated") }
        jsMain { kotlin.srcDir("src/jsMain/generated") }
        named("jniMain") { kotlin.srcDir("src/jniMain/generated") }
        iosMain { kotlin.srcDir("src/iosMain/generated") }
        jvmMain {
            resources.srcDir("src/main/resources")
            dependencies {
                implementation(project(":core-runtime"))
            }
        }
        jvmTest.dependencies {
            implementation(kotlin("test-junit"))
        }
        androidMain.dependencies {
            // libnucleus_pdfium.so + libpdfium.so per ABI: AGP's multiplatform library plugin
            // packages no native code, so they ship in a plain Android library.
            api(project(":pdfium-android"))
        }
    }
}

nucleusNative {
    macos("nucleus_pdfium", "Compiles the PDFium JNI library into macOS dylibs (arm64 + x64), beside libpdfium")
    linux("nucleus_pdfium", "Compiles the PDFium JNI library into the host Linux shared library, beside libpdfium")
    windows("nucleus_pdfium", "Compiles the PDFium JNI library into Windows DLLs (x64 + ARM64), beside pdfium.dll")
}

// ---------- iOS: PDFium's static library packed into the klib ----------

/**
 * Stages PDFium's static archive for both iOS targets (NucleusFramework/pdfium-binaries
 * publishes the `build_type=static` build bblanchon does not), under build/pdfium-ios/.
 */
val buildNativeIos =
    tasks.register<Exec>("buildNativeIos") {
        group = "build"
        description = "Stages PDFium's iOS static libraries"
        val script = layout.projectDirectory.file("src/main/native/ios/build.sh")
        val output = layout.buildDirectory.dir("pdfium-ios")
        inputs.files(fileTree("src/main/native") { include("ios/**", "shared/pdfium.version") })
        outputs.dir(output)
        onlyIf("iOS libraries are staged on macOS") { System.getProperty("os.name").startsWith("Mac") }
        commandLine("bash", script.asFile.absolutePath, output.get().asFile.absolutePath)
    }

/**
 * A header-less cinterop: the generated externals link by @SymbolName, so it only packs the
 * archive into the klib (consumers link nothing themselves) and carries the linker options.
 */
fun KotlinNativeTarget.linkPdfium() {
    val libDir = layout.buildDirectory.dir("pdfium-ios/${konanTarget.name}")
    val defFile = layout.buildDirectory.file("cinterop/$name/pdfium.def")
    val writeDef =
        tasks.register("cinteropDefPdfium${name.replaceFirstChar(Char::uppercaseChar)}") {
            val text =
                listOf(
                    "staticLibraries = libpdfium.a",
                    "libraryPaths = ${libDir.get().asFile.path}",
                    // PDFium needs CoreGraphics / CoreFoundation and the C++ runtime.
                    "linkerOpts = -framework CoreGraphics -framework Foundation -lc++",
                ).joinToString("\n", postfix = "\n")
            inputs.property("text", text)
            outputs.file(defFile)
            doLast { defFile.get().asFile.writeText(text) }
        }
    compilations.getByName("main").cinterops.create("pdfium") {
        definitionFile.set(defFile)
        tasks.named(interopProcessingTaskName) {
            dependsOn(writeDef, buildNativeIos)
            // The klib embeds the archive: a new archive must re-run cinterop.
            inputs.dir(libDir).withPropertyName("pdfiumArchive")
        }
    }
}

// ---------- The generator ----------

val fetchPdfiumLinux =
    tasks.register<FetchArchiveTask>("fetchPdfiumLinuxHeaders") {
        url.set(
            pdfiumVersion.map {
                "https://github.com/bblanchon/pdfium-binaries/releases/download/$it/pdfium-linux-x64.tgz"
            },
        )
        outputDir.set(layout.buildDirectory.dir(pdfiumBuild.map { "pdfium/$it/pdfium-linux-x64" }))
    }

val fetchPdfiumWasm =
    tasks.register<FetchArchiveTask>("fetchPdfiumWasm") {
        url.set(
            pdfiumVersion.map { "https://github.com/bblanchon/pdfium-binaries/releases/download/$it/pdfium-wasm.tgz" },
        )
        outputDir.set(layout.buildDirectory.dir(pdfiumBuild.map { "pdfium/$it/pdfium-wasm" }))
    }

// Not part of the build: run after a pdfium.version bump, review the diff, commit it. Needs
// python3, clang and nm (binutils) on the PATH.
tasks.register<Exec>("generatePdfiumBindings") {
    group = "build"
    description = "Regenerates the PDFium bindings (Kotlin + JNI) from the pinned release's headers"
    val linux = fetchPdfiumLinux.flatMap { it.outputDir }
    val wasm = fetchPdfiumWasm.flatMap { it.outputDir }
    dependsOn(fetchPdfiumLinux, fetchPdfiumWasm)
    val module = layout.projectDirectory.asFile
    val version = pdfiumVersion
    doFirst {
        commandLine(
            "python3",
            "-I",
            module.resolve("generator/generate.py").absolutePath,
            "--include",
            linux
                .get()
                .asFile
                .resolve("include")
                .absolutePath,
            "--library",
            linux
                .get()
                .asFile
                .resolve("lib/libpdfium.so")
                .absolutePath,
            "--wasm-js",
            wasm
                .get()
                .asFile
                .resolve("lib/pdfium.js")
                .absolutePath,
            "--version",
            version.get(),
            "--module",
            module.absolutePath,
        )
    }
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
    coordinates("dev.nucleusframework", "nucleus.pdfium", publishVersion)

    pom {
        name.set("Nucleus PDFium")
        description.set(
            "PDFium's whole C API for Kotlin Multiplatform, generated from its headers: JVM, " +
                "Android, iOS and js (pdfium.wasm).",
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
