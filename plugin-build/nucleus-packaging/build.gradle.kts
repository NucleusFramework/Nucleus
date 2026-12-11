import org.gradle.language.jvm.tasks.ProcessResources
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    `java-library`
    alias(libs.plugins.kotlinxSerialization)
    alias(libs.plugins.vanniktechMavenPublish)
}

// === Sandbox runtime shim source set ===
// Tiny Java-only source set compiled into a standalone JAR embedded as a resource
// (nucleus/sandbox/nucleus-sandbox-shim.jar) inside nucleus-packaging. Kept as a separate source
// set so the shim class never lands on nucleus-packaging's own API classpath — only the packaged
// JAR resource does.
val sandboxShimSourceSet =
    sourceSets.create("sandboxShim") {
        java.setSrcDirs(listOf("src/sandboxShim/java"))
    }

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-serialization-core:${libs.versions.kotlinxSerialization.get()}")
    implementation(kotlin("stdlib"))
    implementation(libs.asm)
    implementation(libs.thumbnailator)

    // S3 auto-update manifest upload (same lightweight URLConnection client as :plugin and :cli).
    implementation(libs.aws.s3) {
        exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
        exclude(group = "software.amazon.awssdk", module = "apache-client")
    }
    implementation(libs.aws.url.connection.client)

    testImplementation(libs.junit)
    testImplementation(sandboxShimSourceSet.output)
}

apply(from = "test-analysis-libraries.gradle.kts")

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        freeCompilerArgs.add("-opt-in=dev.nucleusframework.packaging.ExperimentalNucleusPackagingApi")
        freeCompilerArgs.add("-opt-in=dev.nucleusframework.packaging.InternalNucleusPackagingApi")
    }
}

val sandboxShimJar =
    tasks.register<Jar>("sandboxShimJar") {
        archiveFileName.set("nucleus-sandbox-shim.jar")
        destinationDirectory.set(layout.buildDirectory.dir("sandboxShimEmbed/nucleus/sandbox"))
        from(sandboxShimSourceSet.output.classesDirs)
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }

// Ship shared packaging resources (default ProGuard rules, icons, entitlements, electron-builder
// lockfile, GraalVM L1/L3 metadata, AppX manifest, and the embedded sandbox shim JAR) inside the
// published nucleus-packaging JAR without duplicating files or moving plugin/src/main/resources
// (referenced by CI workflows).
tasks.named<ProcessResources>("processResources") {
    from(rootProject.file("plugin/src/main/resources"))
    from(sandboxShimJar) {
        into("nucleus/sandbox")
    }
}

// Apache-2.0 §4(a): ship third-party notices and license texts alongside derived packaging code.
tasks.named<Jar>("jar") {
    metaInf {
        from(rootProject.file("../THIRD_PARTY_NOTICES.md"))
        from(rootProject.file("../licenses")) {
            into("licenses")
        }
    }
}

mavenPublishing {
    coordinates("dev.nucleusframework", "nucleus-packaging", project.version.toString())

    pom {
        name.set("Nucleus Packaging API")
        description.set("Build-system-agnostic desktop packaging API for Nucleus (JVM & GraalVM).")
        url.set("https://github.com/NucleusFramework/Nucleus")

        licenses {
            license {
                name.set("MIT License")
                url.set("https://opensource.org/licenses/MIT")
            }
            license {
                name.set("Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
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

// Use Detekt with type resolution for check, matching :plugin and :cli.
tasks.named("check").configure {
    this.setDependsOn(
        this.dependsOn.filterNot {
            it is TaskProvider<*> && it.name == "detekt"
        } + tasks.named("detektMain"),
    )
}
