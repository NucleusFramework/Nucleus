pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        // Jewel, for the plugin's tests
        maven("https://www.jetbrains.com/intellij-repository/releases") {
            content { includeGroup("org.jetbrains.jewel") }
        }
        maven("https://www.jetbrains.com/intellij-repository/snapshots") {
            content { includeGroup("org.jetbrains.jewel") }
        }
    }

    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}

plugins {
    id("com.gradle.develocity") version "4.6.1"
}

develocity {
    buildScan.termsOfUseUrl = "https://gradle.com/terms-of-service"
    buildScan.termsOfUseAgree = "yes"
    buildScan.publishing.onlyIf {
        System.getenv("GITHUB_ACTIONS") == "true" &&
            it.buildResult.failures.isNotEmpty()
    }
}

rootProject.name = ("NucleusPlugin")

include(":plugin")
