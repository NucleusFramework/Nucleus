import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// YouTube playback as a bare video surface: the official IFrame Player API (controls hidden) in
// the webview module's WebView, driven from Kotlin through its JS bridge. No native code of its
// own: every target is commonMain, the platform only names the page's origin.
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
        namespace = "dev.nucleusframework.youtube"
        compileSdk = 37
        minSdk = 21
        withHostTest {}
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    iosArm64()
    iosSimulatorArm64()

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser { testTask { enabled = false } }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":webview"))
            implementation(libs.compose.runtime)
            implementation(libs.compose.ui)
            implementation(libs.compose.foundation)
            implementation(libs.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        jvmMain.dependencies {
            // The page's origin is the app id the plugin bakes in.
            implementation(project(":core-runtime"))
        }
        val jvmTest by getting {
            dependencies {
                implementation(project(":nucleus-application"))
                implementation(compose.desktop.currentOs)
                implementation(libs.jna.jpms)
                implementation(libs.jna.platform.jpms)
            }
        }
        wasmJsMain.dependencies {
            implementation(libs.kotlinx.browser)
        }
        getByName("androidHostTest").dependencies {
            implementation(kotlin("test-junit"))
        }
    }
}

// The wasm tests are disabled (no browser on the build machines), so there is no executable to
// bundle Skiko with: the Compose plugin's guard for that setup does not apply.
tasks.matching { it.name == "checkComposeUiTestConfigurationForWasmJs" }.configureEach { enabled = false }

tasks.named<Test>("jvmTest") {
    useJUnitPlatform()
    // The torture drives real players on a real desktop, against youtube.com: one JVM at a time,
    // and only when asked (`-PyoutubeTorture=true`), since it needs the network and YouTube.
    maxParallelForks = 1
    systemProperty("nucleus.youtube.torture", providers.gradleProperty("youtubeTorture").orNull ?: "")
    systemProperty("nucleus.youtube.torture.seed", providers.gradleProperty("youtubeSeed").orNull ?: "")
    systemProperty("nucleus.youtube.torture.iterations", providers.gradleProperty("youtubeIterations").orNull ?: "")
    systemProperty("nucleus.youtube.torture.scenario", providers.gradleProperty("youtubeScenario").orNull ?: "")
}

mavenPublishing {
    coordinates("dev.nucleusframework", "nucleus.youtube-player", publishVersion)

    pom {
        name.set("Nucleus YouTube Player")
        description.set(
            "Compose Multiplatform YouTube player surface: the YouTube IFrame Player API, controls " +
                "hidden, in the Nucleus WebView, driven from Kotlin.",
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
