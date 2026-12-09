import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    alias(libs.plugins.kotlinComposePlugin)
    alias(libs.plugins.jetbrainsCompose)
    id("nucleus.native-module")
    `java-test-fixtures`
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
    implementation(project(":darkmode-detector"))
    implementation(libs.compose.desktop.common)
    implementation(libs.compose.components.resources)
    implementation(libs.coroutines.core)

    testImplementation(kotlin("test"))
    testImplementation(compose.desktop.currentOs)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.jna.jpms)
    testImplementation(libs.jna.platform.jpms)

    // Probes shared with tray-app's tests (X11, D-Bus, AppKit, a headless GNOME Shell).
    testFixturesImplementation(kotlin("test"))
    testFixturesImplementation(compose.desktop.currentOs)
    testFixturesImplementation(libs.coroutines.core)
    testFixturesImplementation(libs.jna.jpms)
    testFixturesImplementation(libs.jna.platform.jpms)
}

// The test fixtures are for tray-app's tests only: never published.
// afterEvaluate: the sources variant is only added once the publishing plugin has configured itself.
afterEvaluate {
    val java = components["java"] as AdhocComponentWithVariants
    listOf("testFixturesApiElements", "testFixturesRuntimeElements", "testFixturesSourcesElements").forEach { name ->
        configurations.findByName(name)?.let { java.withVariantsFromConfiguration(it) { skip() } }
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        optIn.add("dev.nucleusframework.tray.InternalNucleusTrayApi")
    }
}

tasks.test {
    useJUnitPlatform()
    // The Windows torture suite drives the real notification area; keep it to one JVM.
    maxParallelForks = 1
    systemProperty("nucleus.tray.torture.seed", providers.gradleProperty("traySeed").orNull ?: "")
    systemProperty("nucleus.tray.torture.iterations", providers.gradleProperty("trayIterations").orNull ?: "")
    // CI: an E2E that cannot run (no display, no dbus-daemon) fails instead of skipping.
    systemProperty("nucleus.tray.e2e.required", providers.gradleProperty("trayE2eRequired").orNull ?: "")
    // macOS: freed memory is overwritten, so a use after free in the AppKit backend crashes the
    // test JVM instead of reading stale but plausible values.
    if (System
            .getProperty("os.name")
            .orEmpty()
            .lowercase()
            .contains("mac")
    ) {
        environment("MallocScribble", "1")
    }
}

nucleusNative {
    reachabilityMetadata()
    macos("nucleus_tray")
    linux("nucleus_tray")
    windows("nucleus_tray")
}

mavenPublishing {
    coordinates("dev.nucleusframework", "nucleus.tray", publishVersion)

    pom {
        name.set("Nucleus Tray")
        description.set(
            "Native system tray icon and menu for Compose Desktop " +
                "(Shell_NotifyIcon, NSStatusItem, StatusNotifierItem)",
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
