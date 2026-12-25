import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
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

dependencies {
    api(project(":window-core"))
    api(project(":aot-runtime"))
    // api: nucleusApplication bridges Compose's isSystemInDarkTheme() to the
    // reactive OS detector, so consumers always get darkmode-detector on the
    // compile + runtime classpath (and may call isSystemInDarkMode() directly).
    api(project(":darkmode-detector"))
    implementation(project(":core-runtime"))
    implementation(project(":graalvm-runtime"))
    // macOS single-instance watcher: FSEvents instead of the JDK's polling WatchService.
    implementation(project(":fs-watcher"))
    // Native context menu: NSMenu on macOS. Windows and Linux are Compose
    // flyouts (Fluent / Adwaita). The macOS library no-ops when the dylib
    // is missing.
    implementation(project(":menu-macos"))
    // Spellcheck (Linux Hunspell, macOS NSSpellChecker, Windows ISpellChecker).
    // `api` because SpellcheckContextMenu / NucleusSpellcheckInstaller expose SpellcheckSession.
    api(project(":spellcheck"))
    // api: NucleusApplicationScope extends Compose's ApplicationScope, so the
    // supertype must be visible on consumers' compile classpath.
    api(libs.compose.desktop.common)

    // Tao is the only window backend: `nucleusApplication` always drives its
    // native event loop, and the public window/dialog scopes expose Tao types.
    // `api` so consumers get it without declaring it themselves.
    api(project(":window-runtime"))

    // compileOnly: nucleusApplication initializes FileKit only when the app
    // ships it (see FileKitIntegration.kt), and withFileKitDialogSettings is
    // only callable by an app that has filekit-dialogs; never forced on consumers.
    compileOnly(libs.filekit.core)
    compileOnly(libs.filekit.dialogs)
    // compileOnly: NucleusWindow.share is only callable by an app that already builds a
    // ShareRequest, i.e. that has nucleus.share; never forced on consumers.
    compileOnly(project(":share"))
    // compileOnly: NucleusWindow.print is likewise only for apps that have nucleus.print.
    compileOnly(project(":print"))
    // compileOnly: NucleusWindow.authenticate likewise needs nucleus.authentication on the app's side.
    compileOnly(project(":authentication"))
    // compileOnly: NucleusWindow.requestLocationAuthorization is only useful to an app that
    // already depends on nucleus.location; never forced on consumers.
    compileOnly(project(":location"))

    testImplementation(libs.junit)
    testImplementation(libs.filekit.core)
    testImplementation(libs.filekit.dialogs)
    testImplementation(project(":share"))
    testImplementation(compose.desktop.currentOs)
    testImplementation("org.jetbrains.compose.ui:ui-test-junit4:${libs.versions.compose.get()}")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        optIn.add("dev.nucleusframework.window.ExperimentalNucleusApi")
    }
}

// #636 regression guard: the Compose applier-mismatch diagnostic is a warning,
// so ComposableTargetIsolationFixture would silently rot. Escalate it to an
// error for the test compilation, where that fixture lives.
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    compilerOptions.freeCompilerArgs.add("-Xwarning-level=COMPOSE_APPLIER_CALL_MISMATCH:error")
}

/**
 * Live process E2E for the system-theme bridge (needs a display / D-Bus on Linux).
 * Not part of `check` — run explicitly: `./gradlew :nucleus-application:systemThemeE2E`
 */
tasks.register<JavaExec>("spellcheckConsumer") {
    group = "verification"
    description =
        "Runs the in-repo spellcheck consumer (nucleusApplication installer + shipped check/suggest)"
    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("dev.nucleusframework.application.spellcheck.SpellcheckConsumerMainKt")
}

/**
 * Writes the test runtime classpath for `scripts/context-menu-wayland-e2e.py`,
 * which launches `ContextMenuE2EMainKt` itself under a nested compositor (a
 * JavaExec would not see the driver's WAYLAND_DISPLAY through the daemon).
 */
tasks.register("contextMenuE2EClasspath") {
    group = "verification"
    description = "Builds the test classes and writes their runtime classpath for the context menu E2E driver"
    dependsOn(tasks.named("testClasses"))
    val output = layout.buildDirectory.file("e2e/context-menu-classpath.txt")
    val classpath = sourceSets["test"].runtimeClasspath
    inputs.files(classpath)
    outputs.file(output)
    doLast {
        output
            .get()
            .asFile
            .apply { parentFile.mkdirs() }
            .writeText(classpath.asPath)
    }
}

/**
 * Process E2E for FileKit auto-initialization: each scenario boots a real
 * `nucleusApplication` in its own JVM, one of them on a classpath without FileKit.
 * Not part of `check` — run explicitly: `./gradlew :nucleus-application:fileKitE2E`
 */
tasks.register<JavaExec>("fileKitE2E") {
    group = "verification"
    description = "Boots nucleusApplication with and without FileKit and checks what FileKit resolves"
    dependsOn(tasks.named("testClasses"))
    val runtimeClasspath = sourceSets["test"].runtimeClasspath
    classpath = runtimeClasspath
    mainClass.set("dev.nucleusframework.application.filekit.FileKitE2EMainKt")
    doFirst {
        systemProperty("fileKitE2E.classpath", runtimeClasspath.asPath)
        systemProperty(
            "fileKitE2E.classpathWithoutFileKit",
            runtimeClasspath.filter { !it.name.startsWith("filekit-") }.asPath,
        )
    }
}

tasks.register<JavaExec>("systemThemeE2E") {
    group = "verification"
    description =
        "Boots a real Compose application under ProvideNucleusSystemTheme and " +
        "asserts isSystemInDarkTheme() matches the native detector"
    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("dev.nucleusframework.application.NucleusApplicationSystemThemeE2EMainKt")
    systemProperty(
        "systemThemeE2E.report",
        layout.buildDirectory
            .file("reports/system-theme-e2e.report")
            .get()
            .asFile
            .absolutePath,
    )
}

mavenPublishing {
    coordinates("dev.nucleusframework", "nucleus.nucleus-application", publishVersion)

    pom {
        name.set("Nucleus Application")
        description.set(
            "Unified entry point for a Nucleus desktop application on the " +
                "no-AWT Tao backend, exposing a portable window handle.",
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
