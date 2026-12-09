import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Compose Multiplatform video player, imported from kdroidFilter/ComposeMediaPlayer: the
// surface, fullscreen, subtitles and picture-in-picture over media-engine's MediaPlaybackState.
// Desktop frames reach Compose through window-runtime's TextureView with no CPU copy.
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
        namespace = "dev.nucleusframework.mediaplayer"
        compileSdk = 37
        minSdk = 23
        androidResources { enable = true }
        withHostTest {}
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    iosArm64()
    iosSimulatorArm64()

    // Web: an HTML <video>, shared by both targets in webMain. Its tests need a browser,
    // which the build machines do not provide.
    js {
        browser { testTask { enabled = false } }
    }

    // The web conformance runner (WebConformanceTest) needs a real Chrome: opt in with
    // -PmediaWebE2e=true. See karma.config.d/media-conformance.js.
    val webE2e = providers.gradleProperty("mediaWebE2e").orNull == "true"

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser {
            testTask {
                enabled = webE2e
                environment(
                    "NUCLEUS_MEDIA_FIXTURES",
                    layout.projectDirectory
                        .dir("fixtures")
                        .asFile.absolutePath,
                )
                environment("NUCLEUS_MEDIA_SCENARIO", providers.gradleProperty("mediaScenario").orNull ?: "")
            }
        }
        // The runner composes real surfaces: the test bundle must carry Skiko's runtime, which
        // only an executable gets.
        if (webE2e) binaries.executable()
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            // ImageBitmap (loadVideoThumbnail) and Modifier are in the public API.
            api(libs.compose.ui)
            implementation(libs.coroutines.core)
            api(project(":media-engine"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
        jvmMain.dependencies {
            // The fullscreen player is a Nucleus window; Dispatchers.Main is Tao's loop.
            implementation(project(":nucleus-application"))
            implementation(project(":window-runtime"))
            implementation(project(":core-runtime"))
        }
        // The imported desktop tests are JUnit 4 (Assume skips the other OSes' backends).
        jvmTest.dependencies {
            implementation(kotlin("test-junit"))
            // The desktop E2E harness: a real nucleusApplication, screen read-back, Win32 helpers.
            implementation(project(":screen-capture"))
            implementation(project(":examples:media-player-conformance"))
            implementation(compose.desktop.currentOs)
            implementation(libs.jna.jpms)
            implementation(libs.jna.platform.jpms)
        }
        getByName("androidHostTest").dependencies {
            implementation(kotlin("test-junit"))
            implementation(libs.coroutines.test)
        }
        androidMain.dependencies {
            implementation(libs.coroutines.android)
            implementation(libs.androidcontextprovider)
            implementation(libs.media3.ui)
            implementation(libs.androidx.activity.compose)
            implementation(libs.androidx.core.ktx)
            implementation(libs.androidx.lifecycle.runtime.ktx)
        }
        wasmJsTest.dependencies {
            implementation(project(":examples:media-player-conformance"))
            implementation(libs.coroutines.test)
        }
        webMain.dependencies {
            implementation(libs.kotlinx.browser)
            implementation(libs.compose.ui)
        }
    }
}

// The web tests are disabled (no browser on the build machines), so there is no executable
// to bundle Skiko with: the Compose plugin's guard for that setup does not apply.
tasks
    .matching {
        it.name == "checkComposeUiTestConfigurationForWasmJs" ||
            it.name == "checkComposeUiTestConfigurationForJs"
    }.configureEach { enabled = false }

tasks.named<Test>("jvmTest") {
    // The desktop E2E (MediaPlayerDesktopSuite) drives real players on a real desktop: opt-in,
    // one JVM at a time. `-PmediaE2e=true`, `-PmediaScenario=conformance:<name>`, `-PmediaSeed=<seed>`.
    maxParallelForks = 1
    systemProperty(
        "nucleus.mediaplayer.fixtures",
        layout.projectDirectory
            .dir("fixtures")
            .asFile.absolutePath,
    )
    systemProperty("nucleus.mediaplayer.e2e", providers.gradleProperty("mediaE2e").orNull ?: "")
    systemProperty("nucleus.mediaplayer.scenario", providers.gradleProperty("mediaScenario").orNull ?: "")
    systemProperty("nucleus.mediaplayer.seed", providers.gradleProperty("mediaSeed").orNull ?: "")
    systemProperty("nucleus.mediaplayer.iterations", providers.gradleProperty("mediaIterations").orNull ?: "")
}

mavenPublishing {
    coordinates("dev.nucleusframework", "nucleus.media-player", publishVersion)

    pom {
        name.set("Nucleus Media Player")
        description.set(
            "Compose Multiplatform video player: Media Foundation, AVFoundation and GStreamer on " +
                "desktop, Media3 on Android, AVPlayer on iOS and an HTML video element on the web.",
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

// The subtitle parsers are derived from AndroidX Media3 (Apache-2.0): its notice travels with
// the binaries — see THIRD_PARTY_NOTICES.md §12.
tasks.named<Jar>("jvmJar") {
    metaInf {
        from(rootProject.file("THIRD_PARTY_NOTICES.md"))
        from(rootProject.file("licenses")) {
            into("licenses")
        }
    }
}
