import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Writes documents in common Kotlin alone, without native code nor dependency: PDF, and XPS for the Windows printing
// path. See docs/internals/document-writer.md.
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKotlinMultiplatformLibrary)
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

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    android {
        namespace = "dev.nucleusframework.document"
        compileSdk = 36
        minSdk = 21
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    iosArm64()
    iosSimulatorArm64()

    js {
        // The tests need no browser: Node runs them, with more time than Mocha's two seconds to fuzz.
        browser { testTask { enabled = false } }
        nodejs { testTask { useMocha { timeout = "120s" } } }
    }

    sourceSets {
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        jvmTest.dependencies {
            // PDFium, to read back what the module writes.
            implementation(project(":pdf"))
            implementation(libs.coroutines.core)
        }
    }
}

tasks.withType<Test>().configureEach {
    // Fuzzing: -PdocumentSeed replays a run, -PdocumentIterations multiplies its length.
    systemProperty("nucleus.document.seed", providers.gradleProperty("documentSeed").orNull ?: "")
    systemProperty("nucleus.document.iterations", providers.gradleProperty("documentIterations").orNull ?: "")
    maxHeapSize = "2g"
}

mavenPublishing {
    coordinates("dev.nucleusframework", "nucleus.document-writer", publishVersion)

    pom {
        name.set("Nucleus Document Writer")
        description.set(
            "Writes PDF and XPS documents in pure Kotlin Multiplatform: embedded font subsets, shaped text, vector " +
                "drawings, images; and for PDF outlines, links, forms, PDF/A, PDF/UA, encryption and signatures.",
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
