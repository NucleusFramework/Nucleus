import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// MPEG-DASH for media-engine, kept out of it so an app that plays no DASH carries none of it (the
// pattern of Media3's media3-exoplayer-dash): ExoPlayer's DASH module on Android (found by
// DefaultMediaSourceFactory on the classpath), dash.js over MSE on the web (registered with the
// web engine when this module loads). Media Foundation plays DASH natively: the desktop target
// carries nothing. AVFoundation has no DASH: macOS and iOS do not play it.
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

    compilerOptions {
        optIn.add("dev.nucleusframework.mediaplayer.InternalMediaPlayerApi")
    }

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    android {
        namespace = "dev.nucleusframework.mediaplayer.dash"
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
        }
        androidMain.dependencies {
            api(libs.media3.exoplayer.dash)
        }
        webMain.dependencies {
            implementation(libs.kotlinx.browser)
        }
        jsMain.dependencies { implementation(npm("dashjs", libs.versions.dashjs.get())) }
        wasmJsMain.dependencies { implementation(npm("dashjs", libs.versions.dashjs.get())) }
    }
}

mavenPublishing {
    coordinates("dev.nucleusframework", "nucleus.media-dash", publishVersion)

    pom {
        name.set("Nucleus Media DASH")
        description.set(
            "MPEG-DASH for the Nucleus media players: ExoPlayer's DASH module on Android, dash.js " +
                "on the web; Media Foundation plays it natively on Windows.",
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
