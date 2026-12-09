import org.jetbrains.kotlin.gradle.dsl.JvmTarget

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

kotlin {
    // AGP's JdkImageTransform cannot jlink against JDK 25 yet (see examples/cmp-demo).
    jvmToolchain(21)

    // The module's own API is experimental: opt in to it everywhere inside the module.
    compilerOptions {
        optIn.add("dev.nucleusframework.securestorage.ExperimentalNucleusSecureStorageApi")
    }

    // Desktop: the Rust JNI bridge over keyring-rs. The crate and its libraries keep the
    // JVM-module layout (src/main/native, src/main/resources) shared by every JNI module's CI.
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    // Android and iOS talk to the platform directly: no Rust.
    android {
        namespace = "dev.nucleusframework.securestorage"
        compileSdk = 36
        // Android Keystore AES keys.
        minSdk = 23
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    iosArm64()
    iosSimulatorArm64 {
        // The Keychain E2E (scripts/secure-storage-ios-e2e.sh) runs the test binary as an app,
        // with the entitlements a simulator reads from the binary itself (as Xcode embeds them):
        // without a keychain-access-groups entitlement every SecItem call fails.
        providers.gradleProperty("secureStorageIosEntitlements").orNull?.let { dir ->
            binaries.getTest("DEBUG").linkerOpts(
                "-Wl,-sectcreate,__TEXT,__entitlements,$dir/entitlements.plist",
                "-Wl,-sectcreate,__TEXT,__ents_der,$dir/entitlements.der",
            )
        }
    }
    iosX64()

    // No web target: a browser has no store that keeps a secret out of reach of the page's own
    // scripts, and may evict the site's storage at any time.

    sourceSets {
        commonMain.dependencies {
            api(libs.coroutines.core)
            // AES-GCM, HKDF, HMAC, SHA-256 and the secure random of every in-process cipher.
            // One provider per platform rather than provider-optimal, which would also pull
            // OpenSSL and WebCrypto: the JDK's JCA on desktop and Android, CryptoKit on iOS
            // (CommonCrypto has no public AES-GCM).
            implementation(libs.cryptography.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
        jvmMain {
            resources.srcDir("src/main/resources")
            // Code both JVMs share (java.io only): the crash-safe secret file writer.
            kotlin.srcDir("src/jvmShared/kotlin")
            dependencies {
                compileOnly(project(":graalvm-annotations"))
                implementation(project(":core-runtime"))
                implementation(libs.cryptography.provider.jdk)
            }
        }
        androidMain {
            kotlin.srcDir("src/jvmShared/kotlin")
            dependencies {
                implementation(libs.coroutines.android)
                implementation(libs.cryptography.provider.jdk)
            }
        }
        iosMain.dependencies {
            implementation(libs.cryptography.provider.cryptokit)
        }
        // The torture engine (src/torture), shared with the iOS suite and
        // examples/secure-storage-android-demo.
        jvmTest {
            kotlin.srcDir("src/torture/kotlin")
        }
        iosTest {
            kotlin.srcDir("src/torture/kotlin")
        }
    }
}

// Torture suites: `-PsecureStorageSeed=<seed>` replays a run, `-PsecureStorageIterations=<n>`
// scales it (both printed by every run as `[torture] … seed=`).
tasks.named<Test>("jvmTest") {
    systemProperty("nucleus.secureStorage.torture.seed", providers.gradleProperty("secureStorageSeed").orNull ?: "")
    systemProperty(
        "nucleus.secureStorage.torture.iterations",
        providers.gradleProperty("secureStorageIterations").orNull ?: "",
    )
}

nucleusNative {
    reachabilityMetadata()
    macos("nucleus_secure_storage", "Compiles the Rust keyring bridge into macOS dylibs (arm64 + x64)")
    linux("nucleus_secure_storage", "Compiles the Rust keyring bridge into the host Linux shared library")
    windows("nucleus_secure_storage", "Compiles the Rust keyring bridge into Windows DLLs (x64 + ARM64)")
}

mavenPublishing {
    coordinates("dev.nucleusframework", "nucleus.secure-storage", publishVersion)

    pom {
        name.set("Nucleus Secure Storage")
        description.set(
            "Secrets in the OS credential store for Kotlin Multiplatform (macOS / iOS Keychain, Windows " +
                "Credential Manager, Linux Secret Service and Flatpak Secret portal, Android Keystore), " +
                "and SafeStorage encryption with a key kept there.",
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
