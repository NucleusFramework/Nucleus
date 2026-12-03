import org.gradle.language.jvm.tasks.ProcessResources
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Locale

plugins {
    kotlin("jvm")
    application
    alias(libs.plugins.kotlinxSerialization)
}

dependencies {
    implementation(project(":nucleus-packaging"))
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
        freeCompilerArgs.add("-opt-in=dev.nucleusframework.packaging.ExperimentalNucleusPackagingApi")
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

val generateCliBuildConfig =
    tasks.register("generateCliBuildConfig") {
        val outputDir = layout.buildDirectory.dir("generated/buildconfig")
        val versionInput = project.version.toString()
        inputs.property("version", versionInput)
        outputs.dir(outputDir)
        doLast {
            val file = outputDir.get().asFile.resolve("dev/nucleusframework/cli/CliBuildConfig.kt")
            file.parentFile.mkdirs()
            file.writeText(
                """
                package dev.nucleusframework.cli

                /** Build-time constants of the Nucleus CLI. */
                internal object CliBuildConfig {
                    const val VERSION: String = "$versionInput"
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

// Native AOT binary compiled with GraalVM `native-image` (zero JVM required at runtime).
// Resolves GraalVM from -PgraalvmHome, GRAALVM_HOME, JAVA_HOME, cached Nucleus GraalVM toolchains, or PATH.
tasks.register("nativeBinary") {
    group = "distribution"
    description = "Compiles the Nucleus packaging CLI into a standalone GraalVM native binary."
    dependsOn(fatJar)

    val jarProvider = fatJar.flatMap { it.archiveFile }
    val outDirProvider = layout.buildDirectory.dir("native")
    val quickMode = providers.gradleProperty("quick").map { it.toBoolean() }.orElse(false)
    val explicitGraalvmHome = providers.gradleProperty("graalvmHome").orNull

    inputs.file(jarProvider)
    inputs.property("quick", quickMode)
    outputs.dir(outDirProvider)

    doLast {
        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        val isLinux = System.getProperty("os.name").lowercase().contains("linux")
        val exeSuffix = if (isWindows) ".exe" else ""
        val nativeImageBin = if (isWindows) "native-image.cmd" else "native-image"

        fun findNativeImage(home: File?): File? {
            if (home == null || !home.isDirectory) return null
            val direct = home.resolve("bin/$nativeImageBin")
            if (direct.isFile) return direct
            val macContents = home.resolve("Contents/Home/bin/$nativeImageBin")
            if (macContents.isFile) return macContents
            return null
        }

        val userHome = File(System.getProperty("user.home"))
        val cachedGraalHomes =
            listOf(
                userHome.resolve(".gradle/nucleus/graalvm"),
                userHome.resolve(".nucleus/graalvm"),
            ).filter { it.isDirectory }
                .flatMap { root ->
                    root
                        .walkTopDown()
                        .maxDepth(4)
                        .filter { it.isFile && it.name == nativeImageBin && it.parentFile?.name == "bin" }
                        .toList()
                }.sortedByDescending { it.absolutePath }

        val nativeImage =
            findNativeImage(explicitGraalvmHome?.let(::File))
                ?: findNativeImage(System.getenv("GRAALVM_HOME")?.let(::File))
                ?: findNativeImage(System.getenv("JAVA_HOME")?.let(::File))
                ?: cachedGraalHomes.firstOrNull()
                ?: System
                    .getenv("PATH")
                    ?.split(File.pathSeparatorChar)
                    ?.map { File(it, nativeImageBin) }
                    ?.firstOrNull { it.isFile }
                ?: error(
                    "GraalVM native-image not found. Pass -PgraalvmHome=<path>, set GRAALVM_HOME, " +
                        "or run `nucleus graalvm analyze-metadata` / install GraalVM.",
                )

        val outDir = outDirProvider.get().asFile.apply { mkdirs() }
        val outputBinary = outDir.resolve("nucleus$exeSuffix")

        // Reuse Nucleus's own curated AWT / Graphics2D / platform GraalVM reachability metadata so
        // headless ImageIO + Thumbnailator (icon resizing for Linux/Flathub/AppX/DMG) works natively.
        val graalResDir = project(":plugin").file("src/main/resources/nucleus/graalvm")
        val platformJsonName =
            when {
                isWindows -> "windows-reachability-metadata.json"
                System.getProperty("os.name").lowercase().contains("mac") -> "macos-reachability-metadata.json"
                else -> "linux-reachability-metadata.json"
            }
        val metaSources =
            listOf(
                "jdk-awt" to graalResDir.resolve("library-metadata/jdk-awt.json"),
                "jdk-graphics2d" to graalResDir.resolve("library-metadata/jdk-graphics2d.json"),
                "platform" to graalResDir.resolve("platform-metadata/$platformJsonName"),
            )
        val metaDirs =
            metaSources.mapNotNull { (name, src) ->
                if (!src.isFile) return@mapNotNull null
                val dir = outDir.resolve("metadata/$name").apply { mkdirs() }
                // Strip Nucleus's custom "_meta" header block so GraalVM's strict schema validator accepts the file.
                val cleaned =
                    src
                        .readText()
                        .replace(Regex("""^\s*\{\s*"_meta"\s*:\s*\{[^}]*\}\s*,\s*""", RegexOption.DOT_MATCHES_ALL), "{\n")
                dir.resolve("reachability-metadata.json").writeText(cleaned)
                dir.absolutePath
            }

        val cmd =
            mutableListOf(
                nativeImage.absolutePath,
                "--no-fallback",
                "--enable-url-protocols=http,https",
                "-Djava.awt.headless=true",
                "-H:+UnlockExperimentalVMOptions",
                "-H:Name=${outputBinary.absolutePath}",
                "-jar",
                jarProvider.get().asFile.absolutePath,
            )
        if (metaDirs.isNotEmpty()) {
            cmd += "-H:ConfigurationFileDirectories=${metaDirs.joinToString(",")}"
        }
        if (quickMode.get()) {
            cmd += "-Ob"
        }

        logger.lifecycle("Compiling Nucleus CLI native binary with ${nativeImage.absolutePath}...")
        val process =
            ProcessBuilder(cmd)
                .directory(outDir)
                .redirectErrorStream(true)
                .start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        if (exitCode != 0) {
            logger.error(output)
            error("GraalVM native-image failed with exit code $exitCode")
        }

        if (isLinux && outputBinary.isFile) {
            val strip = File("/usr/bin/strip")
            if (strip.isFile) {
                ProcessBuilder(strip.absolutePath, "--strip-unneeded", outputBinary.absolutePath)
                    .inheritIO()
                    .start()
                    .waitFor()
            }
        }
        val sizeMb = String.format(Locale.US, "%.1f", outputBinary.length() / (1024.0 * 1024.0))
        logger.lifecycle("Built GraalVM native binary: ${outputBinary.absolutePath} ($sizeMb MB)")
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
