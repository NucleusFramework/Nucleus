import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

// Compose Multiplatform WebView, imported from NucleusFramework/ComposeNativeWebview.
// Desktop embeds the platform engine through window-runtime's NativeView (WebView2 on
// Windows, WKWebView on macOS, WebKitGTK on Linux); Android, iOS and the web are pure Kotlin.
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKotlinMultiplatformLibrary)
    alias(libs.plugins.kotlinComposePlugin)
    alias(libs.plugins.jetbrainsCompose)
    alias(libs.plugins.kotlinxSerialization)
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
    }

    // Desktop: the JNI bridges keep the JVM-module layout (src/main/native,
    // src/main/resources) shared by every JNI module's CI.
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    android {
        namespace = "dev.nucleusframework.webview"
        compileSdk = 37
        minSdk = 21
        withHostTest {}
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    listOf(iosArm64(), iosSimulatorArm64()).forEach { it.setUpObserverInterop() }

    // Web: an IFrame. Its tests need a browser, which the build machines do not provide.
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser { testTask { enabled = false } }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.runtime)
            implementation(libs.compose.ui)
            implementation(libs.compose.foundation)
            implementation(libs.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
        jvmMain {
            resources.srcDir("src/main/resources")
            dependencies {
                compileOnly(project(":graalvm-annotations"))
                // The desktop WebView is a NativeView: it needs the Tao window runtime.
                api(project(":window-runtime"))
                implementation(project(":core-runtime"))
            }
        }
        val jvmTest by getting {
            dependencies {
                implementation(project(":nucleus-application"))
                implementation(compose.desktop.currentOs)
                implementation(libs.jna.jpms)
                implementation(libs.jna.platform.jpms)
            }
        }
        androidMain.dependencies {
            implementation(libs.coroutines.android)
            // <input type=file>: the system picker through the Activity Result registry (#1002).
            implementation(libs.androidx.activity.compose)
        }
        getByName("androidHostTest").dependencies {
            implementation(kotlin("test-junit"))
        }
    }
}

/** iOS: KVO observer protocol the WKWebView implementation subclasses. */
fun KotlinNativeTarget.setUpObserverInterop() {
    val path = projectDir.resolve("src/nativeInterop/cinterop/observer")
    binaries.all {
        linkerOpts("-F $path", "-ObjC")
    }
    compilations.getByName("main") {
        cinterops.create("observer") {
            compilerOpts("-F $path")
        }
    }
}

nucleusNative {
    reachabilityMetadata()
    macos("nucleus_webview", "Compiles the WKWebView JNI backend into macOS dylibs (arm64 + x64)")
    linux("nucleus_webview", "Compiles the WebKitGTK JNI backend into the host Linux shared library")
    windows("nucleus_webview", "Compiles the WebView2 JNI backend into Windows DLLs (x64 + ARM64)")
}

// The wasm tests are disabled (no browser on the build machines), so there is no executable to
// bundle Skiko with: the Compose plugin's guard for that setup does not apply.
tasks.matching { it.name == "checkComposeUiTestConfigurationForWasmJs" }.configureEach { enabled = false }

tasks.named<Test>("jvmTest") {
    useJUnitPlatform()
    // The torture suites drive real WebView2 instances on a real desktop: one JVM at a time.
    maxParallelForks = 1
    systemProperty("nucleus.webview.torture.seed", providers.gradleProperty("webviewSeed").orNull ?: "")
    systemProperty("nucleus.webview.torture.iterations", providers.gradleProperty("webviewIterations").orNull ?: "")
    // One scenario by name, e.g. `-PwebviewScenario=ipc --tests '*WindowsWebViewTortureTest*named*'`.
    systemProperty("nucleus.webview.torture.scenario", providers.gradleProperty("webviewScenario").orNull ?: "")
    // CI: an E2E that cannot run (no WebView2 Runtime, no display) fails instead of skipping.
    systemProperty("nucleus.webview.e2e.required", providers.gradleProperty("webviewE2eRequired").orNull ?: "")
}

// The API and the Android / iOS implementations are derived from
// KevinnZou/compose-webview-multiplatform (Apache-2.0): its notice travels with the
// binaries — see THIRD_PARTY_NOTICES.md §10.
tasks.named<Jar>("jvmJar") {
    metaInf {
        from(rootProject.file("THIRD_PARTY_NOTICES.md"))
        from(rootProject.file("licenses")) {
            into("licenses")
        }
    }
}

mavenPublishing {
    coordinates("dev.nucleusframework", "nucleus.webview", publishVersion)

    pom {
        name.set("Nucleus WebView")
        description.set(
            "Compose Multiplatform WebView: WebView2, WKWebView and WebKitGTK on desktop through " +
                "Nucleus NativeView, Android WebView, iOS WKWebView and an IFrame on the web.",
        )
        url.set("https://github.com/NucleusFramework/Nucleus")

        licenses {
            license {
                name.set("Apache License 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0")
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
