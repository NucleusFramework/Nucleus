import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    id("nucleus.native-module")
    alias(libs.plugins.vanniktechMavenPublish)
}

val publishVersion =
    providers
        .environmentVariable("GITHUB_REF")
        .orNull
        ?.removePrefix("refs/tags/v")
        ?: "1.0.0"

dependencies {
    compileOnly(project(":graalvm-annotations"))
    implementation(project(":core-runtime"))
    // What an app draws its pages with.
    api(project(":document-writer"))
    api(libs.coroutines.core)
    testImplementation(kotlin("test"))
    testImplementation(libs.coroutines.test)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

nucleusNative {
    reachabilityMetadata()
    macos("nucleus_print", "Compiles the Rust print bridge into macOS dylibs (arm64 + x64)")
    linux("nucleus_print", "Compiles the Rust print bridge into the host Linux shared library")
    windows("nucleus_print", "Compiles the Rust print bridge into Windows DLLs (x64 + ARM64)")
}

mavenPublishing {
    coordinates("dev.nucleusframework", "nucleus.print", publishVersion)

    pom {
        name.set("Nucleus Print")
        description.set(
            "The native print dialog for JVM desktop apps, and what they draw on its paper: AppKit and PDFKit on " +
                "macOS, the XDG Print portal on Linux, the Win32 dialog and XPS on Windows.",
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
