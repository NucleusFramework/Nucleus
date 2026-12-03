import org.gradle.language.jvm.tasks.ProcessResources
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
}

dependencies {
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

// Make shared packaging resources available during :core unit tests without duplicating files
// or moving plugin/src/main/resources (referenced by CI workflows).
tasks.named<ProcessResources>("processTestResources") {
    from(rootProject.file("plugin/src/main/resources"))
}

// Use Detekt with type resolution for check, matching :plugin and :cli.
tasks.named("check").configure {
    this.setDependsOn(
        this.dependsOn.filterNot {
            it is TaskProvider<*> && it.name == "detekt"
        } + tasks.named("detektMain"),
    )
}
