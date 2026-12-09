import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    id("nucleus.native-module")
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
    api(libs.coroutines.core)
    testImplementation(kotlin("test"))
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

nucleusNative {
    reachabilityMetadata()
    windows("nucleus_system_info")
    macos("nucleus_system_info")
    linux("nucleus_system_info")
}

mavenPublishing {
    coordinates("dev.nucleusframework", "nucleus.system-info", publishVersion)

    pom {
        name.set("Nucleus System Info")
        description.set(
            "Cross-platform system information (CPU, memory, disks, network, processes, hardware) for JVM desktop applications",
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

// Seeds of the power monkey (PowerMonitorMonkeyTest): -Dnucleus.systeminfo.powerMonkeySeed(s)=… on
// the Gradle command line reaches the test JVM.
tasks.withType<Test>().configureEach {
    systemProperties(providers.systemPropertiesPrefixedBy("nucleus.systeminfo.").get())
}
