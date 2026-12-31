import dev.nucleusframework.desktop.application.dsl.AppImageCategory
import dev.nucleusframework.desktop.application.dsl.CompressionLevel
import dev.nucleusframework.desktop.application.dsl.MacWidgetFamily
import dev.nucleusframework.desktop.application.dsl.ReleaseChannel
import dev.nucleusframework.desktop.application.dsl.ReleaseType
import dev.nucleusframework.desktop.application.dsl.SigningAlgorithm
import dev.nucleusframework.desktop.application.dsl.SnapCompression
import dev.nucleusframework.desktop.application.dsl.SnapConfinement
import dev.nucleusframework.desktop.application.dsl.SnapGrade
import dev.nucleusframework.desktop.application.dsl.SnapPlug
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.dsl.WindowsWidgetSize
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Nucleus Lab: the single test bench app. Assembles the Metro graph from every probe module
// and owns the shell (navigation, checks, timeline, sessions) and the packaging.
plugins {
    alias(libs.plugins.kotlin)
    alias(libs.plugins.kotlinComposePlugin)
    alias(libs.plugins.jetbrainsCompose)
    alias(libs.plugins.kotlinxSerialization)
    alias(libs.plugins.metro)
    id("dev.nucleusframework")
}

kotlin {
    jvmToolchain(25)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_25)
        optIn.add("dev.nucleusframework.window.ExperimentalNucleusApi")
        optIn.add("dev.nucleusframework.widget.ExperimentalNucleusWidgetApi")
    }
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(project(":examples:lab:designsystem"))
    implementation(project(":examples:lab:probes:window"))
    implementation(project(":examples:lab:probes:workspace"))
    implementation(project(":examples:lab:probes:input"))
    implementation(project(":examples:lab:probes:rendering"))
    implementation(project(":examples:lab:probes:shell"))
    implementation(project(":examples:lab:probes:notifications"))
    implementation(project(":examples:lab:probes:lifecycle"))
    implementation(project(":examples:lab:probes:updater"))
    implementation(project(":examples:lab:probes:system"))
    implementation(project(":examples:lab:probes:fixtures"))
    implementation(project(":darkmode-detector"))
    // widgets { } in main (the Windows 11 widgets board and WidgetKit hosts come with them).
    implementation(project(":widget-windows"))
    implementation(project(":widget-macos"))
    // The shell's pane layout, saved across launches.
    implementation(libs.kotlinx.serialization.json)

    testImplementation(kotlin("test"))
}

// IntelliJ's icon libraries (Jewel) depend on IntelliJ's fork of kotlinx-coroutines, which ships
// the same classes as kotlinx-coroutines itself: two copies on one classpath, and ProGuard refuses
// the duplicates. The Lab runs on the regular library only.
configurations.configureEach {
    exclude(group = "org.jetbrains.intellij.deps.kotlinx")
    // Same story for JNA: Jewel asks for jna-jpms, other libraries for jna — identical classes.
    exclude(group = "net.java.dev.jna", module = "jna-jpms")
}

// Compiled to class file 69: the app has to run on a 25 JVM, resolved through a toolchain.
val jvm25 =
    javaToolchains
        .launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) }
        .map { it.metadata.installationPath.asFile.absolutePath }

val releaseVersion =
    System
        .getenv("RELEASE_VERSION")
        ?.removePrefix("v")
        ?.takeIf { it.isNotBlank() && it.first().isDigit() }
        ?: "1.0.0"

val nativePackageVersion = releaseVersion.substringBefore("-")

// Flathub's stable remote refuses pre-release versions (dev, alpha, rc…): a dev build goes there
// under the date of its tag (v3.0.0-dev-202611011507 → 2026.11.01). Read outside flathub { },
// whose own releaseVersion would shadow the script's.
val labReleaseTag = "v$releaseVersion"
val flathubReleaseVersion =
    Regex("-dev-(\\d{4})(\\d{2})(\\d{2})\\d{4}$").find(releaseVersion)?.destructured?.let { (year, month, day) ->
        "$year.$month.$day"
    }

nucleus.application {
    mainClass = "dev.nucleusframework.lab.app.MainKt"
    javaHome = jvm25.get()
    jvmArgs(
        // Fixtures relaunch this JVM and need the main class even where sun.java.command is not set.
        "-Dlab.mainClass=dev.nucleusframework.lab.app.MainKt",
        // JNI and FFM (SwiftUI bridge, zstd, every Nucleus native) without JDK 25's restricted-method warnings.
        "--enable-native-access=ALL-UNNAMED",
    )

    // The Lab dogfoods every runtime optimization; partial redraw also gives the rendering
    // probes and the partial-redraw fixtures the Compose patch they inspect.
    nucleusOptimization = true
    // -Pnucleus.lab.noJavaDesktop=true: the java.desktop-free runtime prototype (docs/internals/no-java-desktop.md).
    nucleusOptimization {
        noJavaDesktop = providers.gradleProperty("nucleus.lab.noJavaDesktop").orNull == "true"
        // -Pnucleus.lab.storedJars=false: measure without stored JARs (the master turns them on).
        providers.gradleProperty("nucleus.lab.storedJars").orNull?.let { storedJars = it == "true" }
    }

    graalvm {
        isEnabled = true
        javaLanguageVersion = 25
        imageName = "nucleus-lab"
        // Diagnostics (docs/internals/no-java-desktop.md): extra native-image arguments, space-separated.
        providers
            .gradleProperty("nucleus.lab.nativeImageArgs")
            .orNull
            ?.split(" ")
            ?.let { buildArgs.addAll(it) }
    }

    additionalLaunchers {
        create("nucleus-lab-cli") {
            mainClass = "dev.nucleusframework.lab.app.LabCliKt"
            winConsole = true
        }
    }

    buildTypes {
        release {
            proguard {
                isEnabled = true
                optimize = true
                obfuscate = true
                consumerRules = true
                configurationFiles.from(project.file("proguard-rules.pro"))
            }
        }
    }

    nativeDistributions {
        // The Lab is the reference app of every packaging pipeline (release-desktop, test-packaging).
        targetFormats(*TargetFormat.entries.toTypedArray())
        appResourcesRootDir.set(project.layout.projectDirectory.dir("resources"))
        appName = "Nucleus Lab"
        packageName = "NucleusLab"
        packageVersion = releaseVersion
        homepage = "https://github.com/NucleusFramework/Nucleus"
        description = "Test bench for every Nucleus runtime module"
        cleanupNativeLibs = true
        // Portable cache (metadata only), safe to build in CI and ship to any CPU.
        enableAotCache =
            System.getenv("GITHUB_REF") != null ||
            providers.gradleProperty("nucleus.lab.aot").orNull == "true"
        // Ultra = DEB xz -9e + DMG LZMA; AppImage and portable stay lighter (cold start, self-extract).
        compressionLevel = CompressionLevel.Ultra
        artifactName = $$"${name}-${version}-${os}-${arch}.${ext}"
        // UpdateFeedServer (updater probes), the JDK HttpClient (network probes) and
        // ManagementFactory (identity and watchdog probes).
        modules("jdk.httpserver", "java.net.http", "java.management")

        // Deep links into any probe: nucleus-lab://probe/<id>?key=value
        protocol("NucleusLab", "nucleus-lab")
        fileAssociation(mimeType = "application/x-nucleus-lab", extension = "nlab", description = "Nucleus Lab report")

        // The release the updater probe reads with its GitHub source.
        publish {
            github {
                enabled = true
                owner = "NucleusFramework"
                repo = "Nucleus"
                channel = ReleaseChannel.Latest
                releaseType = ReleaseType.Release
            }
        }

        linux {
            iconFile.set(project.file("packaging/icons/Icon.png"))
            debMaintainer = "Nucleus <dev@nucleusframework.dev>"
            debDepends = listOf("libgtk-3-0")
            debPackageVersion = releaseVersion
            rpmRequires = listOf("gtk3", "libX11")
            rpmPackageVersion = nativePackageVersion
            pacmanDepends = listOf("gtk3", "libx11")
            pacmanPackageVersion = nativePackageVersion
            appImage {
                category = AppImageCategory.Development
                genericName = "Nucleus Lab"
                synopsis = "Test bench for every Nucleus runtime module"
                compressionLevel = CompressionLevel.Normal
            }
            snap {
                name = "nucleus-lab"
                confinement = SnapConfinement.Strict
                grade = SnapGrade.Stable
                summary = "Nucleus test bench"
                base = "core22"
                plugs = listOf(SnapPlug.Desktop, SnapPlug.Home, SnapPlug.Network)
                autoStart = false
                compression = SnapCompression.Xz
            }
            flatpak {
                runtime = "org.freedesktop.Platform"
                runtimeVersion = "24.08"
                sdk = "org.freedesktop.Sdk"
                branch = "master"
                finishArgs = listOf("--share=ipc", "--socket=x11", "--socket=wayland")
            }
            // Flathub repackages the released GraalVM tar.gz, which packageGraalvmTar fills with the
            // metadata below (share/); generateFlathubRepository writes the manifest of
            // github.com/flathub/dev.nucleusframework.Lab.
            flathub {
                appId = "dev.nucleusframework.Lab"
                summary = "Explore the Nucleus desktop APIs"
                releaseVersion = flathubReleaseVersion
                projectLicense = "MIT"
                developerName = "Nucleus"
                archiveUrl =
                    "https://github.com/NucleusFramework/Nucleus/releases/download/v{version}/nucleus-lab-{version}-linux-{arch}.tar.gz"
                // The default finish-args plus the network, which the Lab's HTTP probes need (native-http,
                // native-ssl, native-proxy). Notifications and in-app updates (Flatpak.updates) go
                // through portals and need nothing.
                finishArgs =
                    listOf(
                        "--share=ipc",
                        "--socket=wayland",
                        "--socket=fallback-x11",
                        "--device=dri",
                        "--share=network",
                    )
                description =
                    """
                    Nucleus Lab is the companion app of Nucleus, a toolkit for shipping native JVM desktop applications.
                    Each page of the Lab drives one platform integration live, so you can see how it behaves on your
                    own desktop before using it in an app.

                    Among the integrations it covers:

                    - Desktop notifications, launcher badges and progress
                    - Dark mode, accent color and high contrast detection
                    - Global shortcuts, media controls and the share sheet
                    - Location, spell checking and speech recognition
                    - Window decorations, tabs and docked panels
                    - In-app updates delivered by Flathub
                    """.trimIndent()
                categories = listOf("Development")
                keywords = listOf("nucleus", "kotlin", "compose", "desktop")
                bugtrackerUrl = "https://github.com/NucleusFramework/Nucleus/issues"
                vcsBrowserUrl = "https://github.com/NucleusFramework/Nucleus"
                brandingLight = "#c7d0f0"
                brandingDark = "#242d55"
                iconFile.set(project.file("packaging/flathub/dev.nucleusframework.Lab.png"))
                // Served from the release tag: committed before the tag is cut.
                val shots =
                    "https://raw.githubusercontent.com/NucleusFramework/Nucleus/$labReleaseTag" +
                        "/examples/lab/app/packaging/flathub/screenshots"
                screenshot("$shots/overview.png", "Every probe of the Lab and where this run stands")
                screenshot("$shots/design-system.png", "The same windows themed by Material 2, Material 3 and Jewel")
                screenshot("$shots/appearance.png", "Dark mode, accent color and contrast followed live")
            }
            // GPG signing (deb/rpm) + passwordless self-update. CI: LINUX_GPG_* secrets → gradle.properties;
            // local: packaging/linux-signing.local.properties (gitignored), see the .example next to it.
            signing {
                enabled.set(true)
                silentUpdate.set(true)
                val localSigning = file("packaging/linux-signing.local.properties")
                if (localSigning.isFile) {
                    val props =
                        localSigning
                            .readLines()
                            .map { it.trim() }
                            .filter { it.isNotEmpty() && !it.startsWith("#") && "=" in it }
                            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }

                    fun local(name: String): String? = props[name]?.takeIf { it.isNotEmpty() }
                    local("compose.desktop.linux.signing.keyId")?.let { keyId.set(it) }
                    local("compose.desktop.linux.signing.keyFile")?.let { keyFile.set(file(it)) }
                    local("compose.desktop.linux.signing.passphrase")?.let { passphrase.set(it) }
                }
            }
        }

        windows {
            iconFile.set(project.file("packaging/icons/Icon.ico"))
            packageVersion = nativePackageVersion
            exePackageVersion = nativePackageVersion
            msiPackageVersion = nativePackageVersion
            // Inherited from the former nucleus-demo so installs upgrade in place.
            upgradeUuid = "d24e3b8d-3e9b-4cc7-a5d8-5e2d1f0c9f1b"
            signing {
                // On CI with SignPath, release-desktop.yaml signs the app image and the installers
                // through SignPath instead (the test PFX would otherwise sign the uninstaller).
                enabled = System.getenv("NUCLEUS_SIGNPATH") != "true"
                // Public self-signed test certificate (release-desktop.yaml uses the same password).
                certificateFile.set(file("packaging/KDroidFilter.pfx"))
                certificatePassword = System.getenv("WIN_CSC_KEY_PASSWORD") ?: "ChangeMe-Temp123!"
                algorithm = SigningAlgorithm.Sha256
                timestampServer = "http://timestamp.digicert.com"
            }
            nsis {
                oneClick = false
                allowElevation = true
                perMachine = true
                allowToChangeInstallationDirectory = true
                createDesktopShortcut = true
                createStartMenuShortcut = true
                runAfterFinish = true
                deleteAppDataOnUninstall = false
                multiLanguageInstaller = true
                installerLanguages = listOf("en_US", "fr_FR")
            }
            portable {
                compressionLevel = CompressionLevel.Normal
            }
            appx {
                // Microsoft Store identity: the "Nucleus Lab" reservation of the KDroidFilter account
                // (Partner Center > Product identity). The Store only answers a package that matches it.
                applicationId = "NucleusLab"
                publisherDisplayName = "KdroidFilter"
                displayName = "Nucleus Lab"
                addAutoLaunchExtension = true
                publisher = "CN=D541E802-6D30-446A-864E-2E8ABD2DAA5E"
                identityName = "KdroidFilter.NucleusLab"
                languages = listOf("en-US", "fr-FR")
                backgroundColor = "#001F3F"
                showNameOnTiles = true
                storeLogo.set(project.file("packaging/icons/appx/StoreLogo.png"))
                square44x44Logo.set(project.file("packaging/icons/appx/Square44x44Logo.png"))
                square150x150Logo.set(project.file("packaging/icons/appx/Square150x150Logo.png"))
                wide310x150Logo.set(project.file("packaging/icons/appx/Wide310x150Logo.png"))
            }
            // Windows 11 widgets board (probe shell.windows-widgets), rendered by widgets { } in main.
            widgets {
                widget("LabCounter") {
                    displayName = "Lab counter"
                    description = "A counter driven by the Nucleus Lab widget probe"
                    icon.set(project.file("packaging/widgets/icon.png"))
                    preview.set(project.file("packaging/widgets/preview.png"))
                    previewDark.set(project.file("packaging/widgets/preview-dark.png"))
                    previewLight.set(project.file("packaging/widgets/preview-light.png"))
                    customizable = true
                }
                widget("LabWeb") {
                    displayName = "Lab web"
                    description = "A web widget (European Economic Area) with its Adaptive Card fallback"
                    sizes = listOf(WindowsWidgetSize.Medium, WindowsWidgetSize.Large)
                    // The page LabWebWidget serves itself (onWebRequest), never fetched from the network.
                    webRequestFilter = "https://lab.nucleusframework.dev/*"
                    icon.set(project.file("packaging/widgets/icon.png"))
                    preview.set(project.file("packaging/widgets/preview.png"))
                }
                widget("LabTasks") {
                    displayName = "Lab tasks"
                    description = "A to-do list: add, check, filter and clear tasks from the widget or the app"
                    icon.set(project.file("packaging/widgets/icon.png"))
                    preview.set(project.file("packaging/widgets/tasks-preview.png"))
                    customizable = true
                }
            }
        }

        macOS {
            iconFile.set(project.file("packaging/icons/Icon.icns"))
            layeredIconDir.set(layout.projectDirectory.dir("packaging/icons/macos-layered-icon"))
            packageVersion = nativePackageVersion
            packageBuildVersion = nativePackageVersion
            // Inherited from the former nucleus-demo: the provisioning profiles are issued for it.
            bundleID = "dev.nucleusframework.demo"
            // The system.macAppStore probe's products, served by ./gradlew :examples:lab:app:runStoreKit.
            storeKitConfiguration.set(layout.projectDirectory.file("packaging/macos/NucleusLab.storekit"))
            // Mac App Store provisioning profile, kept out of the repository (it names a team):
            // -Pnucleus.lab.macProvisioningProfile=/path/to/NucleusLab.provisionprofile
            providers.gradleProperty("nucleus.lab.macProvisioningProfile").orNull?.let {
                provisioningProfile.set(file(it))
            }
            appCategory = "public.app-category.developer-tools"
            dockName = "Nucleus Lab"
            // WidgetKit widgets (desktop, Notification Center), rendered by widgets { } in main.
            // LabWeb stays Windows-only: WidgetKit has no web content.
            widgets {
                widget("LabCounter") {
                    displayName = "Lab counter"
                    description = "A counter driven by the Nucleus Lab widget probe"
                    families = listOf(MacWidgetFamily.Small, MacWidgetFamily.Medium)
                }
                widget("LabTasks") {
                    displayName = "Lab tasks"
                    description = "A to-do list: add, check, filter and clear tasks from the widget or the app"
                    families = listOf(MacWidgetFamily.Medium, MacWidgetFamily.Large)
                }
            }
            dmg {
                title = $$"${productName} ${version}"
                iconSize = 128
            }
            // SMAppService probe: a launch agent that only appends a heartbeat line.
            launchAgents {
                agent("dev.nucleusframework.lab.heartbeat") {
                    arguments("--lab-fixture=lifecycle.agent-heartbeat")
                    startInterval(60)
                }
            }
        }
    }
}

tasks.withType<JavaExec>().configureEach {
    System
        .getProperties()
        .stringPropertyNames()
        .filter { it.startsWith("lab.") || it.startsWith("nucleus.") || it.startsWith("partial.demo.") }
        .forEach { systemProperty(it, System.getProperty(it)) }
}
