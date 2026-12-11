import com.android.build.api.dsl.LibraryExtension
import dev.nucleusframework.gradle.FetchArchiveTask
import org.gradle.process.ExecOperations
import javax.inject.Inject

// Android runtime of :pdfium: libnucleus_pdfium.so (a JNI forwarder per PDFium function, PdfiumMemory
// and the android.graphics.Bitmap helpers) and bblanchon's libpdfium.so, per ABI. A plain Android
// library because AGP's multiplatform library plugin packages no native code.
//
// The .so files are built by a plain task calling the NDK's clang, then handed to AGP as a
// generated jniLibs directory (filament-kmp's :android does the same with CMake): unlike
// externalNativeBuild, configuring the build never needs an NDK.
plugins {
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.vanniktechMavenPublish)
}

val publishVersion =
    providers
        .environmentVariable("GITHUB_REF")
        .orNull
        ?.removePrefix("refs/tags/v")
        ?: "1.0.0"

val minSdkVersion = 24

configure<LibraryExtension> {
    namespace = "dev.nucleusframework.pdfium.natives"
    compileSdk = 37
    // The default NDK of GitHub's runner images, so CI never downloads one; overridable locally.
    ndkVersion = providers.gradleProperty("nucleus.android.ndkVersion").getOrElse("27.3.13750724")
    defaultConfig {
        minSdk = minSdkVersion
        // The PDFium callback upcalls (PdfiumCallbackJni), which only native code calls.
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// AGP's JdkImageTransform cannot jlink against JDK 25 yet (see examples/cmp-demo).
java { toolchain { languageVersion.set(JavaLanguageVersion.of(21)) } }

/** One Android ABI: its clang target triple and the bblanchon archive with its libpdfium.so. */
data class AndroidAbi(
    val abi: String,
    val triple: String,
    val archive: String,
)

val abis =
    listOf(
        AndroidAbi("arm64-v8a", "aarch64-linux-android", "pdfium-android-arm64"),
        AndroidAbi("armeabi-v7a", "armv7a-linux-androideabi", "pdfium-android-arm"),
        AndroidAbi("x86_64", "x86_64-linux-android", "pdfium-android-x64"),
        AndroidAbi("x86", "i686-linux-android", "pdfium-android-x86"),
    )

val sharedNative = rootProject.layout.projectDirectory.dir("pdfium/src/main/native/shared")
val pdfiumVersion = providers.fileContents(sharedNative.file("pdfium.version")).asText.map { it.trim() }

val pdfiumReleases = "https://github.com/bblanchon/pdfium-binaries/releases/download"

val fetchTasks =
    abis.associate { abi ->
        abi.abi to
            tasks.register<FetchArchiveTask>("fetchPdfium_${abi.abi.replace('-', '_')}") {
                url.set(pdfiumVersion.map { "$pdfiumReleases/$it/${abi.archive}.tgz" })
                outputDir.set(
                    layout.buildDirectory.dir(
                        pdfiumVersion.map { "pdfium/${it.substringAfterLast('/')}/${abi.archive}" },
                    ),
                )
            }
    }

/** Compiles libnucleus_pdfium.so for every ABI with the NDK's clang, next to the ABI's libpdfium.so. */
abstract class CompileNucleusPdfAndroid
    @Inject
    constructor(
        private val exec: ExecOperations,
    ) : DefaultTask() {
        @get:InputFiles
        @get:PathSensitive(PathSensitivity.RELATIVE)
        abstract val sources: ConfigurableFileCollection

        @get:Internal
        abstract val includeDir: DirectoryProperty

        @get:InputDirectory
        @get:PathSensitive(PathSensitivity.RELATIVE)
        abstract val nativeCommonDir: DirectoryProperty

        /** The unpacked bblanchon archive of each ABI. */
        @get:Internal
        abstract val pdfiumDirs: MapProperty<String, java.io.File>

        @get:InputFiles
        @get:PathSensitive(PathSensitivity.RELATIVE)
        abstract val pdfiumArchives: ConfigurableFileCollection

        @get:Input
        abstract val triples: MapProperty<String, String>

        @get:Internal
        abstract val ndkDirectory: DirectoryProperty

        @get:Input
        abstract val minSdk: Property<Int>

        @get:OutputDirectory
        abstract val outputDir: DirectoryProperty

        @TaskAction
        fun compile() {
            val ndk = ndkDirectory.get().asFile
            check(ndk.isDirectory) { "Android NDK missing: $ndk (sdkmanager \"ndk;<version>\")" }
            val os = System.getProperty("os.name").lowercase()
            val host =
                when {
                    os.contains("mac") -> "darwin-x86_64"
                    os.contains("win") -> "windows-x86_64"
                    else -> "linux-x86_64"
                }
            val clang = ndk.resolve("toolchains/llvm/prebuilt/$host/bin/clang" + if (os.contains("win")) ".exe" else "")
            val root = outputDir.get().asFile.apply { deleteRecursively() }
            triples.get().forEach { (abi, triple) ->
                val pdfium = pdfiumDirs.get().getValue(abi)
                val out = root.resolve(abi).apply { mkdirs() }
                pdfium.resolve("lib/libpdfium.so").copyTo(out.resolve("libpdfium.so"), overwrite = true)
                exec.exec {
                    commandLine(
                        listOf(
                            clang.absolutePath,
                            "--target=$triple${minSdk.get()}",
                            "-shared",
                            "-fPIC",
                            "-O2",
                            "-std=c11",
                            "-fvisibility=hidden",
                            "-Wall",
                            "-Wno-unused-parameter",
                            "-I${includeDir.get().asFile.absolutePath}",
                            "-I${nativeCommonDir.get().asFile.absolutePath}",
                            "-I${pdfium.resolve("include").absolutePath}",
                        ) + sources.files.map { it.absolutePath } +
                            listOf(
                                "-L${out.absolutePath}",
                                "-lpdfium",
                                "-ljnigraphics",
                                // 16 KB pages (Android 15+ devices).
                                "-Wl,-z,max-page-size=16384",
                                "-Wl,--no-undefined",
                                "-s",
                                "-o",
                                out.resolve("libnucleus_pdfium.so").absolutePath,
                            ),
                    )
                }
            }
        }
    }

val compileNucleusPdf =
    tasks.register<CompileNucleusPdfAndroid>("compileNucleusPdf") {
        group = "build"
        description = "Compiles libnucleus_pdfium.so for every Android ABI, beside libpdfium.so"
        sources.from(
            sharedNative.file("pdfium_jni_generated.c"),
            sharedNative.file("pdfium_jni.c"),
            sharedNative.file("pdfium_callbacks_generated.c"),
            layout.projectDirectory.file("src/main/native/nucleus_pdfium_android.c"),
        )
        // PDFium's headers come from the ABI's archive; nothing else is included.
        includeDir.set(sharedNative)
        nativeCommonDir.set(rootProject.layout.projectDirectory.dir("native-common"))
        pdfiumDirs.set(fetchTasks.mapValues { (_, task) -> task.flatMap { it.outputDir }.get().asFile })
        pdfiumArchives.from(fetchTasks.values)
        triples.set(abis.associate { it.abi to it.triple })
        ndkDirectory.set(androidComponents.sdkComponents.ndkDirectory)
        minSdk.set(minSdkVersion)
        outputDir.set(layout.buildDirectory.dir("generated/jniLibs"))
    }

/** Stages PDFium's notices (THIRD_PARTY_NOTICES.md §11) as Java resources of the AAR. */
abstract class StagePdfiumNotices : DefaultTask() {
    @get:InputFiles
    abstract val notices: ConfigurableFileCollection

    @get:InputDirectory
    abstract val licenses: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val fs: FileSystemOperations

    @TaskAction
    fun stage() {
        fs.sync {
            from(notices) { into("META-INF") }
            from(licenses) { into("META-INF/licenses/pdfium") }
            into(outputDir)
        }
    }
}

val pdfiumNotices =
    tasks.register<StagePdfiumNotices>("stagePdfiumNotices") {
        notices.from(rootProject.file("THIRD_PARTY_NOTICES.md"))
        licenses.set(rootProject.layout.projectDirectory.dir("licenses/pdfium"))
        outputDir.set(layout.buildDirectory.dir("generated/pdfiumNotices"))
    }

androidComponents.onVariants { variant ->
    variant.sources.resources?.addGeneratedSourceDirectory(pdfiumNotices, StagePdfiumNotices::outputDir)
    variant.sources.jniLibs?.addGeneratedSourceDirectory(compileNucleusPdf, CompileNucleusPdfAndroid::outputDir)
}

mavenPublishing {
    // Not `nucleus.pdfium-android`: that is the artifactId of :pdfium's own Android target
    // (`nucleus.pdfium` + `-android`), and two publications with one artifactId fail the Central bundle.
    coordinates("dev.nucleusframework", "nucleus.pdfium-android-natives", publishVersion)

    pom {
        name.set("Nucleus PDFium — Android natives")
        description.set("libnucleus_pdfium.so and PDFium's libpdfium.so per Android ABI, for nucleus.pdfium.")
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
