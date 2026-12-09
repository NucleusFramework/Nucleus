import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The media players' engine, with no UI: MediaPlaybackState (transport, position, errors, the
// cross-platform contract) over one native engine per platform. Desktop goes through JNI (Media
// Foundation on Windows, AVFoundation on macOS); Android (Media3), iOS (AVPlayer) and the web
// (an HTML media element) are pure Kotlin. Shared by media-player (video) and audio-player.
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

kotlin {
    // AGP's JdkImageTransform cannot jlink against JDK 25 yet (see examples/cmp-demo).
    jvmToolchain(21)

    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
        optIn.add("dev.nucleusframework.mediaplayer.InternalMediaPlayerApi")
    }

    // Desktop: the JNI bridges keep the JVM-module layout (src/main/native,
    // src/main/resources) shared by every JNI module's CI.
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    android {
        namespace = "dev.nucleusframework.mediaplayer.engine"
        compileSdk = 37
        minSdk = 23
        withHostTest {}
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.compilations.getByName("main") {
            // src/nativeInterop/cinterop/nskeyvalueobserving.def
            cinterops.create("nskeyvalueobserving")
        }
    }

    // Web: an HTML <video>, shared by both targets in webMain. Its tests need a browser,
    // which the build machines do not provide.
    js {
        browser { testTask { enabled = false } }
    }

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser { testTask { enabled = false } }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.runtime)
            // MediaDownloads.downloads is a StateFlow.
            api(libs.coroutines.core)
            api(libs.filekit.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
        jvmMain {
            resources.srcDir("src/main/resources")
            dependencies {
                compileOnly(project(":graalvm-annotations"))
                implementation(project(":core-runtime"))
            }
        }
        jvmTest.dependencies {
            implementation(kotlin("test-junit"))
        }
        getByName("androidHostTest").dependencies {
            implementation(kotlin("test-junit"))
            implementation(libs.coroutines.test)
        }
        androidMain.dependencies {
            implementation(libs.coroutines.android)
            implementation(libs.androidcontextprovider)
            api(libs.media3.exoplayer)
            implementation(libs.media3.datasource)
            implementation(libs.media3.database)
        }
        webMain.dependencies {
            implementation(libs.kotlinx.browser)
        }
    }
}

nucleusNative {
    reachabilityMetadata()
    macos("nucleus_mediaplayer", "Compiles the AVFoundation JNI backend into macOS dylibs (arm64 + x64)")
    linux("nucleus_mediaplayer", "Compiles the GStreamer JNI backend into the host Linux shared library")
    windows("nucleus_mediaplayer", "Compiles the Media Foundation JNI backend into Windows DLLs (x64 + ARM64)")
}

// The web tests are disabled (no browser on the build machines), so there is no executable
// to bundle Skiko with: the Compose plugin's guard for that setup does not apply.
tasks
    .matching {
        it.name == "checkComposeUiTestConfigurationForWasmJs" ||
            it.name == "checkComposeUiTestConfigurationForJs"
    }.configureEach { enabled = false }

// The demuxers (`demux/`), the subtitle parsers (`subtitle/`) and the DASH / Smooth Streaming
// download crawler are ported from AndroidX Media3 (Apache-2.0): its notice travels with the
// binaries — see THIRD_PARTY_NOTICES.md §12.
tasks.named<Jar>("jvmJar") {
    metaInf {
        from(rootProject.file("THIRD_PARTY_NOTICES.md"))
        from(rootProject.file("licenses")) {
            into("licenses")
        }
    }
}

mavenPublishing {
    coordinates("dev.nucleusframework", "nucleus.media-engine", publishVersion)

    pom {
        name.set("Nucleus Media Engine")
        description.set(
            "Media playback engine with no UI, shared by the Nucleus video and audio players: Media " +
                "Foundation and AVFoundation on desktop, Media3 on Android, AVPlayer on iOS and an " +
                "HTML media element on the web.",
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
