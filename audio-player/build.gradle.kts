import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Audio player over media-engine's MediaPlaybackState: the platform's own decoders (Media
// Foundation, AVFoundation, Media3, the browser), so it plays what the video player plays and
// behaves the same way, with no UI and no bundled codec.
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
        optIn.add("dev.nucleusframework.mediaplayer.InternalMediaPlayerApi")
    }

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    android {
        namespace = "dev.nucleusframework.mediaplayer.audio"
        compileSdk = 37
        minSdk = 23
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    iosArm64()
    iosSimulatorArm64()

    js {
        browser { testTask { enabled = false } }
    }

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser { testTask { enabled = false } }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":media-engine"))
            implementation(libs.compose.runtime)
        }
    }
}

// No browser tests, so no executable to bundle Skiko with: the Compose plugin's guard does not apply.
tasks
    .matching {
        it.name == "checkComposeUiTestConfigurationForWasmJs" ||
            it.name == "checkComposeUiTestConfigurationForJs"
    }.configureEach { enabled = false }

mavenPublishing {
    coordinates("dev.nucleusframework", "nucleus.audio-player", publishVersion)

    pom {
        name.set("Nucleus Audio Player")
        description.set(
            "Kotlin Multiplatform audio player on the platform's own decoders (Media Foundation, " +
                "AVFoundation, Media3, the browser), with the Nucleus video player's behaviour.",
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
