import org.gradle.language.jvm.tasks.ProcessResources
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    `java-gradle-plugin`
    jacoco
    alias(libs.plugins.lighthouse)
    alias(libs.plugins.pluginPublish)
}

dependencyLocking {
    lockAllConfigurations()
}

dependencies {
    implementation(kotlin("stdlib"))
    implementation(gradleApi())
    // :nucleus-packaging classes are embedded directly into :plugin's JAR below so :plugin stays
    // self-contained on the Gradle Plugin Portal with no unpublished POM dependency.
    compileOnly(project(":nucleus-packaging"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-core:${libs.versions.kotlinxSerialization.get()}")

    compileOnly(localGroovy())
    compileOnly(kotlin("gradle-plugin"))
    compileOnly(kotlin("native-utils"))
    compileOnly(libs.agp)
    compileOnly(libs.agp.api)

    implementation(libs.download.task)
    implementation(libs.thumbnailator)
    implementation(libs.asm)

    // S3 auto-update manifest upload. Replaces shelling out to the `aws` CLI.
    // Force the lightweight JDK-HttpURLConnection client to avoid pulling Netty/Apache
    // onto the plugin classpath; we only do simple synchronous PutObject calls.
    implementation(libs.aws.s3) {
        exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
        exclude(group = "software.amazon.awssdk", module = "apache-client")
    }
    implementation(libs.aws.url.connection.client)

    testImplementation(libs.junit)
    testImplementation(project(":nucleus-packaging"))
}

apply(from = "build-config.gradle.kts")

// Real foundation-desktop + skiko-awt jars (with their dependencies) for AwtToolkitFreeTransformTest,
// at the Compose version of the root catalog, FileKit's dialogs jar, plus kotlinx-coroutines-swing
// (aligned on the same coroutines version), which the test leaves out to check the no-Dispatchers.Main
// fallback. The other bytecode-patcher fixtures live in :nucleus-packaging's test-analysis-libraries.
val awtFreeComposeVersion =
    rootDir
        .resolve("../gradle/libs.versions.toml")
        .takeIf { it.isFile }
        ?.readLines()
        ?.firstNotNullOfOrNull { Regex("""^compose\s*=\s*"([^"]+)"""").find(it)?.groupValues?.get(1) }
        ?: (project.findProperty("compose.version")?.toString() ?: "1.10.0")
val testAwtToolkitFreeLibraries: Configuration =
    configurations.create("testAwtToolkitFreeLibraries") {
        isCanBeResolved = true
        isCanBeConsumed = false
    }

dependencies {
    testAwtToolkitFreeLibraries("org.jetbrains.compose.foundation:foundation-desktop:$awtFreeComposeVersion")
    testAwtToolkitFreeLibraries("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
    // FileKit's Swing fallback patch, at the version of the root catalog (gradle/libs.versions.toml).
    testAwtToolkitFreeLibraries("io.github.vinceglb:filekit-dialogs-jvm:0.17.1")
}

tasks.withType<Test>().configureEach {
    systemProperty("test.awtfree.classpath", testAwtToolkitFreeLibraries.asPath)
}

lighthouse {
    enableUnusedDependencyCheck.set(false)
}

// Java 17 is the floor imposed by AGP 9.x, which this plugin compiles against
// (compileOnly) — AGP 9 artifacts are built for 17 and can't be resolved by an
// 11-targeted consumer. Consequence for users: the plugin now needs a Gradle
// daemon on JVM 17+ (which Gradle 9 mandates anyway; Gradle 8 users on JVM 11
// are no longer supported).
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// Embed the sandbox runtime shim JAR built by :nucleus-packaging into :plugin's resources so it
// ships inside the self-contained Gradle plugin JAR and is available on :plugin's test classpath.
tasks.named<ProcessResources>("processResources") {
    from(project(":nucleus-packaging").tasks.named("sandboxShimJar")) {
        into("nucleus/sandbox")
    }
}

// Apache-2.0 §4(a): this JAR is a binary distribution of source derived from the JetBrains Compose
// Multiplatform Gradle plugin, so the attribution notices and the license text must travel with it.
// Copied from the repo root (one level above this included build) so there is a single copy to
// maintain — see THIRD_PARTY_NOTICES.md §1.
val packagingMainClasses =
    project(":nucleus-packaging")
        .extensions
        .getByType<SourceSetContainer>()
        .named("main")
        .map { it.output.classesDirs }

tasks.named<Jar>("jar") {
    from(packagingMainClasses)
    metaInf {
        from(rootProject.file("../THIRD_PARTY_NOTICES.md"))
        from(rootProject.file("../licenses")) {
            into("licenses")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        freeCompilerArgs.add("-opt-in=dev.nucleusframework.ExperimentalNucleusLibrary")
        freeCompilerArgs.add("-opt-in=dev.nucleusframework.packaging.ExperimentalNucleusPackagingApi")
        freeCompilerArgs.add("-opt-in=dev.nucleusframework.packaging.InternalNucleusPackagingApi")
    }
}

gradlePlugin {
    plugins {
        create(property("ID").toString()) {
            id = property("ID").toString()
            implementationClass = property("IMPLEMENTATION_CLASS").toString()
            version = project.version.toString()
            description = property("DESCRIPTION").toString()
            displayName = property("DISPLAY_NAME").toString()
            tags.set(listOf("nucleus", "desktop", "jvm", "packaging"))
        }
    }
}

gradlePlugin {
    website.set(property("WEBSITE").toString())
    vcsUrl.set(property("VCS_URL").toString())
}

// Use Detekt with type resolution for check
tasks.named("check").configure {
    this.setDependsOn(
        this.dependsOn.filterNot {
            it is TaskProvider<*> && it.name == "detekt"
        } + tasks.named("detektMain"),
    )
}

tasks.register("setupPluginUploadFromEnvironment") {
    doLast {
        val key = System.getenv("GRADLE_PUBLISH_KEY")
        val secret = System.getenv("GRADLE_PUBLISH_SECRET")

        if (key == null || secret == null) {
            throw GradleException("gradlePublishKey and/or gradlePublishSecret are not defined environment variables")
        }

        System.setProperty("gradle.publish.key", key)
        System.setProperty("gradle.publish.secret", secret)
    }
}
