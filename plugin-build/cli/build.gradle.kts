import org.gradle.language.jvm.tasks.ProcessResources
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    application
    alias(libs.plugins.kotlinxSerialization)
}

dependencies {
    implementation(project(":core"))
    implementation(kotlin("stdlib"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.asm)
    implementation(libs.thumbnailator)

    // S3 auto-update manifest upload (same lightweight URLConnection client as :plugin).
    implementation(libs.aws.s3) {
        exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
        exclude(group = "software.amazon.awssdk", module = "apache-client")
    }
    implementation(libs.aws.url.connection.client)

    testImplementation(libs.junit)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

application {
    applicationName = "nucleus"
    mainClass.set("dev.nucleusframework.cli.MainKt")
}

// Reuse all embedded packaging resources from :plugin (electron-builder lockfile, GraalVM metadata,
// default icons/entitlements/ProGuard rules, AppX widgets manifest) and the compiled sandbox shim JAR
// so there is a single source of truth across Gradle plugin and CLI.
tasks.named<ProcessResources>("processResources") {
    from(project(":plugin").file("src/main/resources"))
    from(project(":plugin").tasks.named("sandboxShimJar")) {
        into("nucleus/sandbox")
    }
}

val cliVersion = project.version.toString()

val generateCliBuildConfig =
    tasks.register("generateCliBuildConfig") {
        val outputDir = layout.buildDirectory.dir("generated/buildconfig")
        inputs.property("version", cliVersion)
        outputs.dir(outputDir)
        doLast {
            val file = outputDir.get().asFile.resolve("dev/nucleusframework/cli/CliBuildConfig.kt")
            file.parentFile.mkdirs()
            file.writeText(
                """
                package dev.nucleusframework.cli

                /** Build-time constants of the Nucleus CLI. */
                internal object CliBuildConfig {
                    const val VERSION: String = "$cliVersion"
                }
                """.trimIndent() + "\n",
            )
        }
    }

sourceSets.named("main") {
    java.srcDir(generateCliBuildConfig.map { it.outputs.files.singleFile })
}

tasks.named("compileKotlin") {
    dependsOn(generateCliBuildConfig)
}

// Standalone runnable fat JAR for `java -jar nucleus-cli.jar` / JBang / CI distribution.
val fatJar =
    tasks.register<Jar>("fatJar") {
        group = "distribution"
        description = "Builds a self-contained runnable fat JAR for the Nucleus packaging CLI."
        archiveBaseName.set("nucleus-cli")
        archiveClassifier.set("all")
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        manifest {
            attributes["Main-Class"] = "dev.nucleusframework.cli.MainKt"
        }
        from(sourceSets.named("main").get().output)
        dependsOn(configurations.runtimeClasspath)
        from(
            configurations.runtimeClasspath.map { cp ->
                cp.filter { it.name.endsWith(".jar") }.map { zipTree(it) }
            },
        ) {
            exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
        }
    }

// Use Detekt with type resolution for check, matching :plugin.
tasks.named("check").configure {
    this.setDependsOn(
        this.dependsOn.filterNot {
            it is TaskProvider<*> && it.name == "detekt"
        } + tasks.named("detektMain"),
    )
}
