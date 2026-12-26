/*
 * Copyright 2020-2021 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.dsl.FileAssociation
import dev.nucleusframework.desktop.application.dsl.LaunchAgentDefinition
import dev.nucleusframework.desktop.application.dsl.MacAppExtension
import dev.nucleusframework.desktop.application.internal.MacWidgetsPackaging
import dev.nucleusframework.desktop.application.dsl.MacOSSigningSettings
import dev.nucleusframework.desktop.application.internal.LaunchAgentPlistGenerator
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.dsl.UrlProtocol
import dev.nucleusframework.desktop.application.internal.APP_RESOURCES_DIR
import dev.nucleusframework.desktop.application.internal.InfoPlistBuilder
import dev.nucleusframework.desktop.application.internal.MsvcRedistLocator
import dev.nucleusframework.desktop.application.internal.PeSignature
import dev.nucleusframework.desktop.application.internal.InfoPlistBuilder.InfoPlistValue.InfoPlistListValue
import dev.nucleusframework.desktop.application.internal.InfoPlistBuilder.InfoPlistValue.InfoPlistMapValue
import dev.nucleusframework.desktop.application.internal.InfoPlistBuilder.InfoPlistValue.InfoPlistStringValue
import dev.nucleusframework.desktop.application.internal.JvmRuntimeProperties
import dev.nucleusframework.desktop.application.internal.MacAssetsTool
import dev.nucleusframework.desktop.application.internal.MacAppLinks
import dev.nucleusframework.desktop.application.internal.MacSigner
import dev.nucleusframework.desktop.application.internal.MacSignerImpl
import dev.nucleusframework.desktop.application.internal.NoCertificateSigner
import dev.nucleusframework.desktop.application.internal.LauncherClasspathOrder
import dev.nucleusframework.desktop.application.internal.PathingJarClasspath
import dev.nucleusframework.desktop.application.internal.LinuxLauncherPackageQuery
import dev.nucleusframework.desktop.application.internal.PlistKeys
import dev.nucleusframework.desktop.application.internal.SKIKO_LIBRARY_PATH
import dev.nucleusframework.desktop.application.internal.cliArg
import dev.nucleusframework.desktop.application.internal.files.FileCopyingProcessor
import dev.nucleusframework.desktop.application.internal.files.MacJarSignFileCopyingProcessor
import dev.nucleusframework.desktop.application.internal.files.NUCLEUS_BUNDLED_NATIVES_MARKER
import dev.nucleusframework.desktop.application.internal.files.NUCLEUS_NATIVE_LIBRARY_PATH
import dev.nucleusframework.desktop.application.internal.files.SimpleFileCopyingProcessor
import dev.nucleusframework.desktop.application.internal.files.StoredJarFileCopyingProcessor
import dev.nucleusframework.desktop.application.internal.files.nucleusNativeEntries
import dev.nucleusframework.desktop.application.internal.files.copyTo
import dev.nucleusframework.desktop.application.internal.files.copyZipEntry
import dev.nucleusframework.desktop.application.internal.files.findOutputFileOrDir
import dev.nucleusframework.desktop.application.internal.files.hasZipEntry
import dev.nucleusframework.desktop.application.internal.files.isDylibPath
import dev.nucleusframework.desktop.application.internal.files.isJarFile
import dev.nucleusframework.desktop.application.internal.files.mangledName
import dev.nucleusframework.desktop.application.internal.files.normalizedPath
import dev.nucleusframework.desktop.application.internal.files.nucleusNativeDir
import dev.nucleusframework.desktop.application.internal.files.transformJar
import dev.nucleusframework.desktop.application.internal.files.nucleusPackagingOnlyEntries
import dev.nucleusframework.desktop.application.internal.files.unpackNucleusNativeLibs
import dev.nucleusframework.desktop.application.internal.installInfoPlistLocalizations
import dev.nucleusframework.desktop.application.internal.plistDocumentTypes
import dev.nucleusframework.desktop.application.internal.javaOption
import dev.nucleusframework.desktop.application.internal.renameMacAppBundle
import dev.nucleusframework.desktop.application.internal.validation.validate
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.clearDirs
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.currentTarget
import dev.nucleusframework.internal.utils.delete
import dev.nucleusframework.internal.utils.ioFile
import dev.nucleusframework.internal.utils.ioFileOrNull
import dev.nucleusframework.internal.utils.mkdirs
import dev.nucleusframework.internal.utils.notNullProperty
import dev.nucleusframework.internal.utils.nullableProperty
import dev.nucleusframework.internal.utils.stacktraceToString
import dev.nucleusframework.desktop.application.dsl.AdditionalLauncher
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.LocalState
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.process.ExecResult
import org.gradle.work.ChangeType
import org.gradle.work.DisableCachingByDefault
import org.gradle.work.FileChange
import org.gradle.work.InputChanges
import org.jetbrains.kotlin.gradle.internal.ensureParentDirsCreated
import java.io.File
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.io.Serializable
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.ArrayList
import java.util.Calendar
import java.util.HashMap
import java.util.HashSet
import javax.inject.Inject
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile

/**
 * Creates a jpackage app-image (the self-contained application directory with bundled JVM runtime).
 *
 * This task is now exclusively used for app-image creation (TargetFormat.RawAppImage).
 * All final packaging into installer formats (DMG, DEB, RPM, NSIS, etc.) is handled
 * by electron-builder via [AbstractElectronBuilderPackageTask].
 */
@DisableCachingByDefault(because = "Depends on external jpackage tool")
@Suppress("UnnecessaryAbstractClass", "LargeClass") // Its inputs are public API: splitting it would break them.
abstract class AbstractJPackageTask
    @Inject
    constructor(
        @get:Input
        val targetFormat: TargetFormat,
    ) : AbstractJvmToolOperationTask("jpackage") {
        @get:InputFiles
        @get:Classpath
        val files: ConfigurableFileCollection = objects.fileCollection()

        /**
         * A hack to avoid conflicts between jar files in a flat dir.
         * We receive input jar files as a list (FileCollection) of files.
         * At that point we don't have access to jar files' coordinates.
         *
         * Some files can have the same simple names.
         * For example, a project containing two modules:
         *  1. :data:utils
         *  2. :ui:utils
         * produces:
         *  1. <PROJECT>/data/utils/build/../utils.jar
         *  2. <PROJECT>/ui/utils/build/../utils.jar
         *
         *  jpackage expects all files to be in one input directory (not sure),
         *  so the natural workaround to avoid overwrites/conflicts is to add a content hash
         *  to a file name. A better solution would be to preserve coordinates or relative paths,
         *  but it is not straightforward at this point.
         *
         *  The flag is needed for two things:
         *  1. Give users the ability to turn off the mangling, if they need to preserve names;
         *  2. Proguard transformation already flattens jar files & mangles names, so we don't
         *  need to mangle twice.
         */
        @get:Input
        val mangleJarFilesNames: Property<Boolean> = objects.notNullProperty(true)

        /**
         * Indicates that task will get the uber JAR as input.
         */
        @get:Input
        val packageFromUberJar: Property<Boolean> = objects.notNullProperty(false)

        /**
         * Store the app's JARs uncompressed in the app image, so the installer's own compressor
         * sees the class files in the clear. See
         * [dev.nucleusframework.desktop.application.dsl.NucleusOptimizationSettings.storedJars].
         */
        @get:Input
        val storeJarsUncompressed: Property<Boolean> = objects.notNullProperty(false)

        /**
         * Classpath order of [files] when they come from a directory and so carry none (the
         * sandboxed strip task's output): one file name per line, first wins. Unset: [files] is
         * already in classpath order. See [LauncherClasspathOrder].
         */
        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.NONE)
        val classpathOrderFile: RegularFileProperty = objects.fileProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val iconFile: RegularFileProperty = objects.fileProperty()

        @get:Input
        val launcherMainClass: Property<String> = objects.notNullProperty()

        @get:InputFile
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val launcherMainJar: RegularFileProperty = objects.fileProperty()

        @get:Input
        @get:Optional
        val launcherArgs: ListProperty<String> = objects.listProperty(String::class.java)

        @get:Input
        @get:Optional
        val launcherJvmArgs: ListProperty<String> = objects.listProperty(String::class.java)

        @get:Input
        val packageName: Property<String> = objects.notNullProperty()

        @get:Input
        @get:Optional
        val appName: Property<String> = objects.nullableProperty()

        /**
         * Name of the macOS `.app` bundle directory produced by this task, without the `.app`
         * extension.
         *
         * jpackage always names the bundle after its `--name` argument ([packageName]), which also
         * names the launcher and the `.icns`. Renaming only the directory afterwards keeps the app
         * image aligned with the DMG and ZIP built from it, without touching the launcher name the
         * jpackage runtime resolves its `.cfg` from.
         */
        @get:Input
        @get:Optional
        val macBundleName: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val packageDescription: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val packageCopyright: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val packageVendor: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val packageVersion: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val macPackageName: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val macDockName: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val macAppStore: Property<Boolean> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val macAppCategory: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val macMinimumSystemVersion: Property<String> = objects.nullableProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val macEntitlementsFile: RegularFileProperty = objects.fileProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val macRuntimeEntitlementsFile: RegularFileProperty = objects.fileProperty()

        @get:Input
        @get:Optional
        val packageBuildVersion: Property<String> = objects.nullableProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val macProvisioningProfile: RegularFileProperty = objects.fileProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val macRuntimeProvisioningProfile: RegularFileProperty = objects.fileProperty()

        /** `nativeDistributions { appLinks(…) }`: the Universal Links hosts (see [MacAppLinks]). */
        @get:Input
        internal val macAppLinkHosts: ListProperty<String> =
            objects.listProperty(String::class.java).convention(emptyList())

        @get:Input
        @get:Optional
        val winConsole: Property<Boolean> = objects.nullableProperty()

        /** MSVC runtime DLLs copied next to the Windows executable; empty to bundle none. */
        @get:Input
        val winCRuntimeDlls: ListProperty<String> = objects.listProperty(String::class.java)

        @get:InputDirectory
        @get:Optional
        @get:PathSensitive(PathSensitivity.RELATIVE)
        val runtimeImage: DirectoryProperty = objects.directoryProperty()

        @get:Input
        @get:Optional
        internal val nonValidatedMacBundleID: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        internal val macExtraPlistKeysRawXml: Property<String> = objects.nullableProperty()

        @get:InputDirectory
        @get:Optional
        @get:PathSensitive(PathSensitivity.RELATIVE)
        internal val macInfoPlistLocalizationsDir: DirectoryProperty = objects.directoryProperty()

        /** Language → rendered `InfoPlist.strings` content. */
        @get:Input
        internal val macInfoPlistLocalizedStrings: MapProperty<String, String> =
            objects.mapProperty(String::class.java, String::class.java).convention(emptyMap())

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.NONE)
        val javaRuntimePropertiesFile: RegularFileProperty = objects.fileProperty()

        @get:Input
        internal val fileAssociations: SetProperty<FileAssociation> = objects.setProperty(FileAssociation::class.java)

        @get:Input
        internal val urlProtocols: ListProperty<UrlProtocol> = objects.listProperty(UrlProtocol::class.java)

        @get:InputDirectory
        @get:Optional
        @get:PathSensitive(PathSensitivity.RELATIVE)
        internal val macLayeredIcons: DirectoryProperty = objects.directoryProperty()

        @get:Input
        internal val macLaunchAgents: ListProperty<LaunchAgentDefinition> =
            objects.listProperty(LaunchAgentDefinition::class.java).convention(emptyList())

        @get:Internal
        internal val macAppExtensions: ListProperty<MacAppExtension> =
            objects.listProperty(MacAppExtension::class.java).convention(emptyList())

        // Tracks the .appex payload + per-extension entitlements/profiles for up-to-date checks.
        @get:InputFiles
        @get:Optional
        @get:PathSensitive(PathSensitivity.RELATIVE)
        internal val macAppExtensionFiles: ConfigurableFileCollection = objects.fileCollection()

        @get:Input
        @get:Optional
        val macOsSdkVersion: Property<String> = objects.nullableProperty()

        @get:Input
        val sandboxingEnabled: Property<Boolean> = objects.notNullProperty(false)

        /** The `nucleus/native/<dir>/` matching the packaged runtime's platform, e.g. `win32-x64`. */
        @get:Input
        internal val nucleusNativeDir: Property<String> =
            objects.notNullProperty(nucleusNativeDir(currentOS, currentArch))

        @get:Nested
        internal val additionalLaunchers: ListProperty<AdditionalLauncher> =
            objects.listProperty(AdditionalLauncher::class.java)

        private val iconMapping by lazy {
            val icons = fileAssociations.get().mapNotNull { it.iconFile }.distinct()
            if (icons.isEmpty()) return@lazy emptyMap()
            val iconTempNames: List<String> =
                mutableListOf<String>().apply {
                    val usedNames = mutableSetOf("${packageName.get()}.icns")
                    for (icon in icons) {
                        if (icon.exists()) add(uniqueIconName(icon, usedNames))
                    }
                }
            val iconsDir = macAppDir.resolve("Contents").resolve("Resources")
            if (iconsDir.exists()) {
                iconsDir.deleteRecursively()
            }
            icons.zip(iconTempNames) { icon, newName -> icon to iconsDir.resolve(newName) }.toMap()
        }

        private lateinit var jvmRuntimeInfo: JvmRuntimeProperties

        @get:Optional
        @get:Nested
        internal var nonValidatedMacSigningSettings: MacOSSigningSettings? = null

        private val shouldSign: Boolean
            get() = nonValidatedMacSigningSettings?.sign?.get() == true

        private val macSigner: MacSigner? by lazy {
            val nonValidatedSettings = nonValidatedMacSigningSettings
            if (currentOS == OS.MacOS) {
                if (shouldSign) {
                    val validatedSettings =
                        checkNotNull(nonValidatedSettings) { "Missing macOS signing settings" }
                            .validate(nonValidatedMacBundleID, project, macAppStore)
                    MacSignerImpl(validatedSettings, runExternalTool)
                } else {
                    NoCertificateSigner(runExternalTool)
                }
            } else {
                null
            }
        }

        private val macAssetsTool by lazy { MacAssetsTool(runExternalTool, logger) }

        @get:LocalState
        protected val signDir: Provider<Directory> = project.layout.buildDirectory.dir("compose/tmp/sign")

        @get:LocalState
        protected val jpackageResources: Provider<Directory> =
            project.layout.buildDirectory.dir("compose/tmp/resources")

        @get:LocalState
        protected val skikoDir: Provider<Directory> = project.layout.buildDirectory.dir("compose/tmp/skiko")

        @get:LocalState
        protected val nucleusNativesDir: Provider<Directory> =
            project.layout.buildDirectory.dir("compose/tmp/nucleus-natives/$name")

        /** Whether the Nucleus libraries were moved out of the JARs; decided in [prepareWorkingDir]. */
        private var bundleNucleusNatives = false

        @get:Internal
        private val libsDir: Provider<Directory> =
            workingDir.map {
                it.dir("libs")
            }

        @get:Internal
        private val packagedResourcesDir: Provider<Directory> =
            libsDir.map {
                it.dir("resources")
            }

        @get:Internal
        val appResourcesDir: DirectoryProperty = objects.directoryProperty()

        /**
         * The content of [appResourcesDir], tracked: the directory itself is only a location, so a
         * resource added or changed under `appResourcesRootDir` left the app image up to date and
         * silently stale. Resolved lazily, as the directory is produced by `prepareAppResources`.
         */
        @get:InputFiles
        @get:PathSensitive(PathSensitivity.RELATIVE)
        internal val appResourcesFiles: ConfigurableFileCollection =
            objects.fileCollection().from(
                java.util.concurrent.Callable {
                    appResourcesDir.orNull?.asFileTree ?: emptyList<java.io.File>()
                },
            )

        @get:Internal
        private val libsMappingFile: Provider<RegularFile> =
            workingDir.map {
                it.file("libs-mapping.txt")
            }

        /** The Nucleus library entries the libs in [libsDir] were laid out with (none: not bundled). */
        @get:Internal
        private val nucleusNativesLayoutFile: Provider<RegularFile> =
            workingDir.map {
                it.file("nucleus-natives-bundled.txt")
            }

        @get:Internal
        private val libsMapping = FilesMapping()

        override fun makeArgs(tmpDir: File): MutableList<String> =
            super.makeArgs(tmpDir).apply {
                fun appDir(vararg pathParts: String): String {
                    /** For windows we need to pass '\\' to jpackage file, each '\' need to be escaped.
                     Otherwise '$APPDIR\resources' is passed to jpackage,
                     and '\r' is treated as a special character at run time.
                     */
                    val separator = if (currentTarget.os == OS.Windows) "\\\\" else "/"
                    return listOf("${'$'}APPDIR", *pathParts).joinToString(separator) { it }
                }

                cliArg("--input", libsDir)
                cliArg("--runtime-image", runtimeImage)
                cliArg("--resource-dir", jpackageResources)

                javaOption("-D$APP_RESOURCES_DIR=${appDir(packagedResourcesDir.ioFile.name)}")

                val mappedJar =
                    libsMapping[launcherMainJar.ioFile]?.singleOrNull { it.isJarFile }
                        ?: error("Main jar was not processed correctly: ${launcherMainJar.ioFile}")
                val mainJarPath = mappedJar.normalizedPath(base = libsDir.ioFile)
                cliArg("--main-jar", mainJarPath)
                cliArg("--main-class", launcherMainClass)

                if (currentOS == OS.Windows) {
                    cliArg("--win-console", winConsole)
                }
                cliArg("--icon", iconFile)
                launcherArgs.orNull?.forEach {
                    cliArg("--arguments", "'$it'")
                }
                launcherJvmArgs.orNull?.forEach {
                    javaOption(it)
                }
                val skikoPath =
                    when {
                        sandboxingEnabled.get() && currentOS == OS.MacOS -> appDir("..", "Frameworks")
                        sandboxingEnabled.get() -> appDir("resources")
                        else -> appDir()
                    }
                javaOption("-D$SKIKO_LIBRARY_PATH=$skikoPath")
                if (bundleNucleusNatives) {
                    javaOption("-D$NUCLEUS_NATIVE_LIBRARY_PATH=${appDir()}")
                }
                if (currentOS == OS.MacOS) {
                    macDockName.orNull?.let { dockName ->
                        javaOption("-Xdock:name=$dockName")
                    }
                }

                cliArg("--type", targetFormat.id)

                cliArg("--dest", destinationDir)
                cliArg("--verbose", verbose)

                cliArg("--name", packageName)
                cliArg("--description", packageDescription)
                cliArg("--copyright", packageCopyright)
                cliArg("--app-version", packageVersion)
                cliArg("--vendor", packageVendor)

                if (currentOS == OS.MacOS) {
                    cliArg("--mac-package-name", macPackageName)
                    cliArg("--mac-package-identifier", nonValidatedMacBundleID)
                    cliArg("--mac-app-store", macAppStore)
                    cliArg("--mac-app-category", macAppCategory)
                    cliArg("--mac-entitlements", macEntitlementsFile)

                    macSigner?.settings?.let { signingSettings ->
                        cliArg("--mac-sign", true)
                        cliArg("--mac-signing-key-user-name", signingSettings.identity)
                        cliArg("--mac-signing-keychain", signingSettings.keychain)
                        cliArg("--mac-package-signing-prefix", signingSettings.prefix)
                    }
                }

                additionalLaunchers.get().forEach { launcher ->
                    val propertiesFile = workingDir.ioFile.resolve("launcher_${launcher.name}.properties")
                    val escapedPath =
                        if (currentTarget.os == OS.Windows) {
                            propertiesFile.absolutePath.replace("\\", "\\\\")
                        } else {
                            propertiesFile.absolutePath
                        }
                    cliArg("--add-launcher", "${launcher.name}=${escapedPath}")
                }
            }

        private fun invalidateMappedLibs(
            inputChanges: InputChanges,
            layoutChanged: Boolean,
        ): Set<File> {
            val outdatedLibs = HashSet<File>()
            val libsDirFile = libsDir.ioFile

            fun invalidateAllLibs() {
                outdatedLibs.addAll(files.files)

                logger.debug("Clearing all files in working dir: $libsDirFile")
                fileOperations.clearDirs(libsDirFile)
            }

            if (inputChanges.isIncremental && !layoutChanged) {
                val allChanges = inputChanges.getFileChanges(files).asSequence()

                // Whatever goes wrong incrementally, a full invalidation is always correct.
                @Suppress("TooGenericExceptionCaught")
                try {
                    removeChangedLibs(allChanges, outdatedLibs)
                } catch (e: Exception) {
                    logger.debug("Could remove outdated libs incrementally: ${e.stacktraceToString()}")
                    invalidateAllLibs()
                }
            } else {
                invalidateAllLibs()
            }

            return outdatedLibs
        }

        /** Deletes the copies of every changed input and adds the ones still present to [outdatedLibs]. */
        private fun removeChangedLibs(
            changes: Sequence<FileChange>,
            outdatedLibs: MutableSet<File>,
        ) {
            for (change in changes) {
                libsMapping.remove(change.file)?.forEach { fileOperations.delete(it) }
                if (change.changeType != ChangeType.REMOVED) {
                    outdatedLibs.add(change.file)
                }
            }
        }

        /** Returns [icon]'s name, or `name (n).ext` with the first free `n`, and records it in [usedNames]. */
        private fun uniqueIconName(
            icon: File,
            usedNames: MutableSet<String>,
        ): String {
            if (usedNames.add(icon.name)) return icon.name
            return generateSequence(1UL) { it + 1UL }
                .map { n -> "${icon.nameWithoutExtension} ($n).${icon.extension}" }
                .first { usedNames.add(it) }
        }

        private fun jarCopyingProcessor(): FileCopyingProcessor {
            val copying = platformJarCopyingProcessor()
            return if (storeJarsUncompressed.get()) StoredJarFileCopyingProcessor(copying) else copying
        }

        private fun platformJarCopyingProcessor(): FileCopyingProcessor =
            if (currentOS == OS.MacOS) {
                val tmpDirForSign = signDir.ioFile
                fileOperations.clearDirs(tmpDirForSign)
                MacJarSignFileCopyingProcessor(
                    checkNotNull(macSigner) { "No macOS signer" },
                    tmpDirForSign,
                    jvmRuntimeInfo.majorVersion,
                )
            } else {
                SimpleFileCopyingProcessor
            }

        override fun prepareWorkingDir(inputChanges: InputChanges) {
            val libsDir = libsDir.ioFile
            val fileProcessor = jarCopyingProcessor()

            val mangleJarFilesNames = mangleJarFilesNames.get()

            fun copyFileToLibsDir(sourceFile: File): File {
                val targetName =
                    if (mangleJarFilesNames && sourceFile.isJarFile) {
                        sourceFile.mangledName()
                    } else {
                        sourceFile.name
                    }
                val targetFile = libsDir.resolve(targetName)
                fileProcessor.copy(sourceFile, targetFile)
                return targetFile
            }

            // skiko can be bundled to the main uber jar by proguard
            fun File.isMainUberJar() = packageFromUberJar.get() && name == launcherMainJar.ioFile.name

            // Moving the libraries out of the JARs is only safe when the runtime on the classpath
            // knows to look for them next to the JARs. The sandboxed pipeline has its own layout.
            val jars = files.files.filter { it.isJarFile }
            bundleNucleusNatives =
                !sandboxingEnabled.get() &&
                jars.any { jar -> jar.hasZipEntry { it == NUCLEUS_BUNDLED_NATIVES_MARKER } }
            // Only the libraries the Nucleus modules list are moved, wherever they sit (a module may
            // list a dependency's); every other entry, and any JAR without one, stays untouched.
            val nucleusEntries: Set<String> =
                if (bundleNucleusNatives) jars.flatMapTo(sortedSetOf()) { it.nucleusNativeEntries() } else emptySet()
            // Read by the plugin at packaging only (widget-macos' WidgetKit extension): left out of the JARs.
            val packagingOnly: Set<String> =
                if (bundleNucleusNatives) {
                    jars.flatMapTo(sortedSetOf()) { it.nucleusPackagingOnlyEntries() }
                } else {
                    emptySet()
                }
            val layout = (nucleusEntries + packagingOnly).joinToString("\n")
            val layoutFile = nucleusNativesLayoutFile.ioFile
            val layoutChanged = !layoutFile.exists() || layoutFile.readText() != layout

            fun File.withNucleusNativesUnpacked(): List<File> {
                if (!isJarFile || !hasZipEntry { it in nucleusEntries }) return listOf(this)
                val unpackDir = nucleusNativesDir.ioFile.resolve(mangledName())
                fileOperations.clearDirs(unpackDir)
                return unpackNucleusNativeLibs(
                    sourceJar = this,
                    targetJar = unpackDir.resolve(name),
                    libsDir = unpackDir,
                    platformDir = nucleusNativeDir.get(),
                    nucleusEntries = nucleusEntries,
                    packagingOnly = packagingOnly,
                )
            }

            val outdatedLibs = invalidateMappedLibs(inputChanges, layoutChanged)
            for (sourceFile in outdatedLibs) {
                assert(sourceFile.exists()) { "Lib file does not exist: $sourceFile" }

                val unpackedFiles =
                    if (isSkikoForCurrentOS(sourceFile) || sourceFile.isMainUberJar()) {
                        unpackSkikoForCurrentOS(sourceFile, skikoDir.ioFile, fileOperations)
                    } else {
                        listOf(sourceFile)
                    }
                libsMapping[sourceFile] =
                    unpackedFiles
                        .flatMap { it.withNucleusNativesUnpacked() }
                        .map { copyFileToLibsDir(it) }
            }
            layoutFile.writeText(layout)

            copyAppResources(libsDir)
            prepareJpackageResources()
            writeAdditionalLauncherProperties()
        }

        /** Copies the app resources into [packagedResourcesDir] (plus Skiko's `icudtl.dat` when sandboxed). */
        private fun copyAppResources(libsDir: File) {
            // todo: incremental copy
            fileOperations.clearDirs(packagedResourcesDir)
            val destResourcesDir = packagedResourcesDir.ioFile
            val appResourcesDir = appResourcesDir.ioFileOrNull
            if (appResourcesDir != null) {
                for (file in appResourcesDir.walk()) {
                    val relPath = file.relativeTo(appResourcesDir).path
                    val destFile = destResourcesDir.resolve(relPath)
                    if (file.isDirectory) {
                        fileOperations.mkdirs(destFile)
                    } else {
                        file.copyTo(destFile)
                    }
                }
            }

            // When sandboxing is enabled, Skiko's native DLL is in resources/ but its companion
            // data file (icudtl.dat) is extracted by unpackSkikoForCurrentOS to libsDir.
            // Copy it next to the DLL so SkLoadICU can find it.
            if (sandboxingEnabled.get()) {
                val icudtl = libsDir.resolve("icudtl.dat")
                if (icudtl.exists()) {
                    icudtl.copyTo(destResourcesDir.resolve("icudtl.dat"), overwrite = true)
                }
            }
        }

        /** Writes the jpackage resource directory: on macOS the compiled layered icon and `Info.plist`. */
        private fun prepareJpackageResources() {
            fileOperations.clearDirs(jpackageResources)
            if (currentOS == OS.MacOS) {
                val systemVersion = macMinimumSystemVersion.orNull ?: "10.13"

                macLayeredIcons.ioFileOrNull?.let { layeredIcon ->
                    if (layeredIcon.exists()) {
                        // The layered icon is optional: any failure of the external tool keeps the plain icon.
                        @Suppress("TooGenericExceptionCaught")
                        try {
                            macAssetsTool.compileAssets(
                                layeredIcon,
                                workingDir.ioFile,
                                systemVersion,
                            )
                        } catch (e: Exception) {
                            logger.warn("Can not compile layered icon: ${e.message}")
                        }
                    }
                }

                InfoPlistBuilder(macExtraPlistKeysRawXml.orNull)
                    .also { setInfoPlistValues(it) }
                    .writeToFile(jpackageResources.ioFile.resolve("Info.plist"))

                if (macAppStore.orNull == true) {
                    val productDefPlistXml =
                        """
                        <key>os</key>
                        <array>
                        <string>$systemVersion</string>
                        </array>
                        """.trimIndent()
                    InfoPlistBuilder(productDefPlistXml)
                        .writeToFile(jpackageResources.ioFile.resolve("product-def.plist"))
                }
            }
        }

        /** Writes the `--add-launcher` properties file of every additional launcher. */
        private fun writeAdditionalLauncherProperties() {
            additionalLaunchers.get().forEach { launcher ->
                val propertiesFile = workingDir.ioFile.resolve("launcher_${launcher.name}.properties")
                val propertiesFileContent = buildString {
                    launcher.appVersion?.let { append("app-version=$it\n") }
                    launcher.module?.let { append("module=$it\n") }
                    launcher.mainClass?.let { append("main-class=$it\n") }
                    launcher.mainJar?.let { append("main-jar=$it\n") }
                    launcher.jvmArgs?.takeIf { it.isNotEmpty() }?.let { options ->
                        append("java-options=${options.joinToString(" ")}\n")
                    }
                    launcher.args?.takeIf { it.isNotEmpty() }?.let { args ->
                        append("arguments=${args.joinToString(" ")}\n")
                    }
                    launcher.icon.orNull?.asFile?.absolutePath?.let { append("icon=$it\n") }
                    if (currentOS == OS.Windows) {
                        launcher.winConsole?.let { append("win-console=$it\n") }
                    }
                }
                logger.debug("Writing launcher properties file to: ${propertiesFile.absolutePath}")
                propertiesFile.writeText(propertiesFileContent)
                logger.debug("Launcher properties content for ${launcher.name}:\n${propertiesFileContent}")
            }
        }

        override fun checkResult(result: ExecResult) {
            super.checkResult(result)
            // Before signing (macOS) and the pathing-jar collapse (Linux), which both keep the order.
            if (targetFormat == TargetFormat.RawAppImage) {
                LauncherClasspathOrder.apply(destinationDir.ioFile, launcherClasspathOrder(), logger)
            }
            modifyRuntimeOnMacOsIfNeeded()
            if (currentOS == OS.Windows && targetFormat == TargetFormat.RawAppImage) {
                removeLauncherTemplateSignatures()
                MsvcRedistLocator.bundleIntoAppImage(destinationDir.ioFile, winCRuntimeDlls.get(), logger)
            }
            // Linux only: shrink the jpackage launcher's serialized classpath so the parent
            // process's single pipe read cannot short-read (JDK-8380085 / Nucleus #454).
            if (currentOS == OS.Linux && targetFormat == TargetFormat.RawAppImage) {
                PathingJarClasspath.collapseInLinuxAppImage(
                    destinationDir = destinationDir.ioFile,
                    packageName = packageName.get(),
                    logger = logger,
                )
                // Linux only: skip the launcher's `rpm -qf` / `dpkg -S` owner lookup (~100 ms a launch).
                LinuxLauncherPackageQuery.disableInLinuxAppImage(
                    destinationDir = destinationDir.ioFile,
                    packageName = packageName.get(),
                    logger = logger,
                )
            }
            val outputFile = findOutputFileOrDir(destinationDir.ioFile, targetFormat)
            logger.lifecycle("The distribution is written to ${outputFile.canonicalPath}")
        }

        /**
         * Strips the signature jpackage's launchers inherit from a signed template (Microsoft's
         * JDK since 25.0.5.1-1). jpackage then rewrites their resources, which leaves that
         * signature pointing into `.rsrc`: the launcher is unsigned in effect, yet malformed for
         * `signtool` and SignPath, and skipped by the plugin's own signer as already signed.
         */
        private fun removeLauncherTemplateSignatures() {
            val appImage = destinationDir.ioFile.resolve(packageName.get())
            appImage
                .listFiles { file -> file.isFile && file.extension.equals("exe", ignoreCase = true) }
                .orEmpty()
                .filter { PeSignature.removeSignature(it) }
                .forEach { logger.info("[windows] Removed the jpackage template's stale signature from ${it.name}") }
        }

        /** The file names jpackage copied into `--input`, in classpath order, main JAR first. */
        private fun launcherClasspathOrder(): List<String> {
            val sources = files.files.toList()
            val rank =
                classpathOrderFile.orNull
                    ?.asFile
                    ?.takeIf { it.isFile }
                    ?.readLines()
                    ?.filter { it.isNotBlank() }
                    ?.withIndex()
                    ?.associate { (index, name) -> name.trim() to index }
            val ordered = if (rank == null) sources else sources.sortedBy { rank[it.name] ?: Int.MAX_VALUE }
            val mainJar = libsMapping[launcherMainJar.ioFile].orEmpty().filter { it.isJarFile }
            return (mainJar + ordered.flatMap { libsMapping[it].orEmpty() })
                .filter { it.isJarFile }
                .map { it.name }
                .distinct()
        }

        /** Bundle directory name jpackage's macOS output is renamed to, without the `.app` suffix. */
        private val macAppDirName: String
            get() = macBundleName.orNull?.takeIf { it.isNotBlank() } ?: packageName.get()

        /** Final location of the macOS `.app` bundle, after [renameMacAppDirIfNeeded]. */
        private val macAppDir: File
            get() = destinationDir.ioFile.resolve("$macAppDirName.app")

        /**
         * Renames jpackage's `<packageName>.app` output to `<macBundleName>.app`.
         *
         * Runs before signing so the signature is produced against the final layout, and only
         * renames the directory: `Contents/MacOS/<packageName>` and `<packageName>.icns` keep their
         * names because the jpackage launcher resolves `Contents/app/<launcher>.cfg` from its own
         * executable name.
         */
        private fun renameMacAppDirIfNeeded() {
            val jpackageAppDir = destinationDir.ioFile.resolve("${packageName.get()}.app")
            val target = macAppDir
            val renamed =
                try {
                    renameMacAppBundle(from = jpackageAppDir, to = target)
                } catch (e: IllegalStateException) {
                    throw GradleException(e.message ?: "Unable to rename the app bundle", e)
                }
            if (renamed) {
                logger.info("Renamed app bundle to the resolved macOS bundle name: ${target.name}")
            }
        }

        @Suppress("NestedBlockDepth")
        private fun modifyRuntimeOnMacOsIfNeeded() {
            if (currentOS != OS.MacOS || targetFormat != TargetFormat.RawAppImage) return

            renameMacAppDirIfNeeded()

            val appDir = macAppDir
            val runtimeDir = appDir.resolve("Contents/runtime")

            macAssetsTool.assetsFile(workingDir.ioFile).apply {
                if (exists()) {
                    copyTo(appDir.resolve("Contents/Resources/Assets.car"))
                }
            }

            installInfoPlistLocalizations(
                resourcesDir = appDir.resolve("Contents/Resources"),
                localizationsDir = macInfoPlistLocalizationsDir.ioFileOrNull,
                renderedStrings = macInfoPlistLocalizedStrings.get(),
            )

            // Add the provisioning profiles. Not through jpackage's --app-content, which keeps the
            // file's own name (only `embedded.provisionprofile` is a profile to macOS; any other
            // name is unsigned content that fails jpackage's codesign).
            macProvisioningProfile.ioFileOrNull?.copyTo(
                target = appDir.resolve("Contents/embedded.provisionprofile"),
                overwrite = true,
            )
            macRuntimeProvisioningProfile.ioFileOrNull?.copyTo(
                target = runtimeDir.resolve("Contents/embedded.provisionprofile"),
                overwrite = true,
            )
            // Patch the jpackage launcher's LC_BUILD_VERSION to claim the configured
            // macOS SDK version, enabling SDK-gated AppKit features (e.g. Liquid Glass).
            macOsSdkVersion.orNull?.let { sdkVersion ->
                val minVersion = macMinimumSystemVersion.orNull ?: "10.13"
                val launcher = appDir.resolve("Contents/MacOS/${packageName.get()}")
                if (launcher.exists()) {
                    patchMachOSdkVersion(launcher, minVersion, sdkVersion)
                }
            }

            val appEntitlementsFile = macEntitlementsFile.ioFileOrNull
            val runtimeEntitlementsFile = macRuntimeEntitlementsFile.ioFileOrNull

            val macSigner = checkNotNull(macSigner) { "No macOS signer" }
            // Resign the runtime completely (and also the app dir only)
            // Sign all libs and executables in runtime
            runtimeDir.walk().forEach { file ->
                val path = file.toPath()
                if (path.isRegularFile(LinkOption.NOFOLLOW_LINKS) && (path.isExecutable() || file.name.isDylibPath)) {
                    macSigner.sign(file, runtimeEntitlementsFile)
                }
            }

            if (sandboxingEnabled.get()) {
                moveNativeLibsToFrameworks(appDir, macSigner, appEntitlementsFile)
            }

            // Generate and embed launch agent plists before signing
            val launchAgentDefs = macLaunchAgents.get()
            if (launchAgentDefs.isNotEmpty()) {
                val destDir = appDir.resolve("Contents/Library/LaunchAgents")
                for (agent in launchAgentDefs) {
                    LaunchAgentPlistGenerator.generate(agent, destDir, packageName.get())
                }
            }

            // Embed and sign app extensions (.appex) into Contents/PlugIns before sealing the app.
            embedAndSignAppExtensions(appDir, macSigner)
            warnIfHostEntitlementsBlockExtensions(appEntitlementsFile)

            macSigner.sign(runtimeDir, runtimeEntitlementsFile, forceEntitlements = true)
            val bundleEntitlementsFile =
                MacAppLinks.bundleEntitlements(
                    declaredHosts = macAppLinkHosts.get(),
                    appDir = appDir,
                    entitlements = appEntitlementsFile,
                    provisioningProfile = macProvisioningProfile.ioFileOrNull,
                    signed = macSigner.settings != null,
                    runTool = runExternalTool,
                    logger = logger,
                    workDir = temporaryDir,
                )
            macSigner.sign(appDir, bundleEntitlementsFile, forceEntitlements = true)

            if (iconMapping.isNotEmpty()) {
                for ((originalIcon, newIcon) in iconMapping) {
                    if (originalIcon.exists()) {
                        newIcon.ensureParentDirsCreated()
                        originalIcon.copyTo(newIcon)
                    }
                }
            }
        }

        /**
         * Copies each configured app extension into `Contents/PlugIns/`, embeds its own
         * provisioning profile, and signs it inside-out with its own entitlements. The outer
         * app is sealed afterwards (without `--deep`), which preserves these signatures.
         */
        private fun embedAndSignAppExtensions(
            appDir: File,
            macSigner: MacSigner,
        ) {
            val extensions = macAppExtensions.get()
            if (extensions.isEmpty()) return

            val plugInsDir = appDir.resolve("Contents/PlugIns")
            for (extension in extensions) {
                val source =
                    extension.appex
                        ?: error("appExtension '${extension.name}': no .appex file configured (call appex(...))")
                check(source.exists()) {
                    "appExtension '${extension.name}': .appex not found at ${source.absolutePath}"
                }
                plugInsDir.mkdirs()
                val dest = plugInsDir.resolve(source.name)
                dest.deleteRecursively()
                // `cp -R`, not `copyRecursively`: Kotlin's copy streams file contents and drops the
                // POSIX mode, so the extension's executable lost its +x and launchd could not spawn
                // it (#394). cp keeps the mode bits and any framework symlinks intact.
                runExternalTool(File("/bin/cp"), listOf("-R", source.absolutePath, plugInsDir.absolutePath))

                // Embed the extension's own provisioning profile.
                extension.provisioningProfile?.copyTo(
                    target = dest.resolve("Contents/embedded.provisionprofile"),
                    overwrite = true,
                )

                // Sign the extension inside-out with its OWN entitlements.
                signBundleInsideOut(dest, extension.entitlements, macSigner)
            }
        }

        /**
         * The default entitlements relax the hardened runtime for the JVM. A host app that ships a
         * network extension has been reported not to launch with these keys (#394); the fix is a
         * custom `entitlementsFile` without them — modern JDKs only need `allow-jit`.
         */
        private fun warnIfHostEntitlementsBlockExtensions(appEntitlementsFile: File?) {
            // The Nucleus widget extension launches fine beside the JVM's default entitlements.
            val userExtensions = macAppExtensions.get().filter { it.name != MacWidgetsPackaging.EXTENSION_NAME }
            if (userExtensions.isEmpty() || appEntitlementsFile == null) return
            val offending =
                listOf(
                    "com.apple.security.cs.allow-unsigned-executable-memory",
                    "com.apple.security.cs.disable-library-validation",
                ).filter { appEntitlementsFile.readText().contains(it) }
            if (offending.isNotEmpty()) {
                logger.warn(
                    "macOS app extensions are embedded but the host entitlements ($appEntitlementsFile) " +
                        "still grant ${offending.joinToString()}. Apps hosting a Network Extension have " +
                        "been reported to fail to launch with these keys; set macOS { entitlementsFile } " +
                        "to a plist without them (allow-jit is enough for the JVM).",
                )
            }
        }

        /**
         * Signs a nested bundle (e.g. an `.appex`) inside-out: nested executables/dylibs in its
         * `Contents/Frameworks` first, then the bundle itself with its [entitlements].
         */
        private fun signBundleInsideOut(
            bundle: File,
            entitlements: File?,
            macSigner: MacSigner,
        ) {
            val frameworks = bundle.resolve("Contents/Frameworks")
            if (frameworks.exists()) {
                frameworks.walk().forEach { file ->
                    val path = file.toPath()
                    if (path.isRegularFile(LinkOption.NOFOLLOW_LINKS) &&
                        (path.isExecutable() || file.name.isDylibPath)
                    ) {
                        macSigner.sign(file, entitlements)
                    }
                }
            }
            macSigner.sign(bundle, entitlements, forceEntitlements = true)
        }

        /**
         * Moves native libraries from `Contents/app/resources/` to `Contents/Frameworks/`
         * (Apple convention for sandboxed apps) and signs them.
         */
        private fun moveNativeLibsToFrameworks(
            appDir: File,
            macSigner: MacSigner,
            entitlementsFile: File?,
        ) {
            val resourcesDir = appDir.resolve("Contents/app/resources")
            val frameworksDir = appDir.resolve("Contents/Frameworks")
            if (resourcesDir.exists()) {
                frameworksDir.mkdirs()
                resourcesDir.walk().forEach { file ->
                    if (file == resourcesDir) return@forEach
                    if (file.isDirectory) return@forEach
                    if (file.name.isDylibPath || file.name == "icudtl.dat") {
                        val target = frameworksDir.resolve(file.relativeTo(resourcesDir).path)
                        target.parentFile.mkdirs()
                        Files.move(file.toPath(), target.toPath())
                    }
                }
                // Clean up empty directories left in resources/
                resourcesDir
                    .walk()
                    .sortedDescending()
                    .filter { it.isDirectory && it != resourcesDir && it.listFiles()?.isEmpty() == true }
                    .forEach { it.delete() }
            }
            // Sign native libs in Frameworks/
            if (frameworksDir.exists()) {
                frameworksDir.walk().forEach { file ->
                    val path = file.toPath()
                    if (path.isRegularFile(LinkOption.NOFOLLOW_LINKS) && file.name.isDylibPath) {
                        macSigner.sign(file, entitlementsFile)
                    }
                }
            }
        }

        private fun patchMachOSdkVersion(
            binary: File,
            minVersion: String,
            sdkVersion: String,
        ) {
            val vtool = File("/usr/bin/vtool")
            if (!vtool.exists()) {
                logger.warn(
                    "vtool not found at /usr/bin/vtool — skipping macOS SDK version patch. " +
                        "Install Xcode Command Line Tools to enable this feature.",
                )
                return
            }
            logger.lifecycle("Patching ${binary.name} LC_BUILD_VERSION: minos=$minVersion sdk=$sdkVersion")
            // Remove existing code signature (vtool cannot modify signed binaries)
            runExternalTool(
                tool = File("/usr/bin/codesign"),
                args = listOf("--remove-signature", binary.absolutePath),
                checkExitCodeIsNormal = false,
            )
            runExternalTool(
                tool = vtool,
                args =
                    listOf(
                        "-set-build-version",
                        "macos",
                        minVersion,
                        sdkVersion,
                        "-tool",
                        "ld",
                        "0.0",
                        "-replace",
                        "-output",
                        binary.absolutePath,
                        binary.absolutePath,
                    ),
            )
            // No need to re-sign here — the existing signing code runs right after
        }

        override fun initState() {
            jvmRuntimeInfo = JvmRuntimeProperties.readFromFile(javaRuntimePropertiesFile.ioFile)

            val mappingFile = libsMappingFile.ioFile
            if (mappingFile.exists()) {
                // Drops an unreadable mapping file whatever the failure, then rethrows it.
                @Suppress("TooGenericExceptionCaught")
                try {
                    libsMapping.loadFrom(mappingFile)
                } catch (e: Exception) {
                    fileOperations.delete(mappingFile)
                    throw e
                }
                logger.debug("Loaded libs mapping from $mappingFile")
            }
        }

        override fun saveStateAfterFinish() {
            val mappingFile = libsMappingFile.ioFile
            libsMapping.saveTo(mappingFile)
            logger.debug("Saved libs mapping to $mappingFile")
        }

        private fun setInfoPlistValues(plist: InfoPlistBuilder) {
            check(currentOS == OS.MacOS) { "Current OS is not macOS: $currentOS" }

            val systemVersion = macMinimumSystemVersion.orNull ?: "10.13"
            plist[PlistKeys.LSMinimumSystemVersion] = systemVersion
            plist[PlistKeys.CFBundleDevelopmentRegion] = "English"
            plist[PlistKeys.CFBundleAllowMixedLocalizations] = "true"
            val packageName = packageName.get()
            plist[PlistKeys.CFBundleExecutable] = packageName
            plist[PlistKeys.CFBundleIconFile] = "$packageName.icns"
            val bundleId =
                nonValidatedMacBundleID.orNull
                    ?: launcherMainClass.get().substringBeforeLast(".")
            plist[PlistKeys.CFBundleIdentifier] = bundleId
            plist[PlistKeys.CFBundleInfoDictionaryVersion] = "6.0"
            val displayName = appName.orNull ?: packageName
            plist[PlistKeys.CFBundleName] = displayName
            plist[PlistKeys.CFBundleDisplayName] = displayName
            plist[PlistKeys.CFBundlePackageType] = "APPL"
            val packageVersion = packageVersion.get()
            plist[PlistKeys.CFBundleShortVersionString] = packageVersion
            // If building for the App Store, use "utilities" as default just like jpackage.
            val category =
                macAppCategory.orNull
                    ?: (if (macAppStore.orNull == true) "public.app-category.utilities" else null)
            plist[PlistKeys.LSApplicationCategoryType] = category ?: "Unknown"
            val packageBuildVersion = packageBuildVersion.orNull ?: packageVersion
            plist[PlistKeys.CFBundleVersion] = packageBuildVersion
            val year = Calendar.getInstance().get(Calendar.YEAR)
            plist[PlistKeys.NSHumanReadableCopyright] = packageCopyright.orNull
                ?: "Copyright (C) $year"
            plist[PlistKeys.NSSupportsAutomaticGraphicsSwitching] = "true"
            plist[PlistKeys.NSHighResolutionCapable] = "true"
            if (macAppStore.orNull == true) {
                plist[PlistKeys.ITSAppUsesNonExemptEncryption] = false
            }
            val fileAssociationMutableSet = fileAssociations.get()
            if (fileAssociationMutableSet.isNotEmpty()) {
                plist[PlistKeys.CFBundleDocumentTypes] =
                    plistDocumentTypes(fileAssociationMutableSet, iconMapping, "$packageName.icns")
            }

            val protocols = urlProtocols.get()
            if (protocols.isNotEmpty()) {
                plist[PlistKeys.CFBundleURLTypes] =
                    protocols.map { protocol ->
                        InfoPlistMapValue(
                            PlistKeys.CFBundleURLName to InfoPlistStringValue(protocol.name),
                            PlistKeys.CFBundleURLSchemes to
                                InfoPlistListValue(protocol.schemes.map { InfoPlistStringValue(it) }),
                        )
                    }
            }

            if (macAssetsTool.assetsFile(workingDir.ioFile).exists()) {
                macLayeredIcons.orNull?.let { plist[PlistKeys.CFBundleIconName] = it.asFile.name.removeSuffix(".icon") }
            }
        }
    }

// Serializable is only needed to avoid breaking configuration cache:
// https://docs.gradle.org/current/userguide/configuration_cache.html#config_cache:requirements
private class FilesMapping : Serializable {
    // A var because readObject reassigns it: deserialization runs no initializer.
    @Suppress("DoubleMutabilityForCollection")
    private var mapping = HashMap<File, List<File>>()

    operator fun get(key: File): List<File>? = mapping[key]

    operator fun set(
        key: File,
        value: List<File>,
    ) {
        mapping[key] = value
    }

    fun remove(key: File): List<File>? = mapping.remove(key)

    fun loadFrom(mappingFile: File) {
        mappingFile.readLines().forEach { line ->
            if (line.isNotBlank()) {
                val paths = line.splitToSequence(File.pathSeparatorChar)
                val lib = File(paths.first())
                val mappedFiles = paths.drop(1).mapTo(ArrayList()) { File(it) }
                mapping[lib] = mappedFiles
            }
        }
    }

    fun saveTo(mappingFile: File) {
        mappingFile.parentFile.mkdirs()
        mappingFile.bufferedWriter().use { writer ->
            mapping.entries
                .sortedBy { (k, _) -> k.absolutePath }
                .forEach { (k, values) ->
                    (sequenceOf(k) + values.asSequence())
                        .joinTo(writer, separator = File.pathSeparator, transform = { it.absolutePath })
                }
        }
    }

    private fun writeObject(stream: ObjectOutputStream) {
        stream.writeObject(mapping)
    }

    @Suppress("UNCHECKED_CAST")
    private fun readObject(stream: ObjectInputStream) {
        mapping = stream.readObject() as HashMap<File, List<File>>
    }

    private companion object {
        private const val serialVersionUID: Long = 1L
    }
}

// Compose 1.13 ships every platform's Skiko native in one `skiko-awt-runtime-all` jar.
private fun isSkikoForCurrentOS(lib: File): Boolean =
    lib.name.endsWith(".jar") &&
        (
            lib.name.contains("skiko-awt-runtime-${currentOS.id}-${currentArch.id}") ||
                lib.name.contains(SKIKO_RUNTIME_ALL)
        )

private const val SKIKO_RUNTIME_ALL = "skiko-awt-runtime-all"

// Any Skiko native library, with or without its `.sha256`, for any OS / arch.
private val SKIKO_NATIVE_ENTRY = Regex("""^(lib)?skiko-(linux|macos|windows)-[a-z0-9]+\.(so|dylib|dll)$""")

private const val SKIKO_ICU_DATA = "icudtl.dat"

/**
 * Whether [fileName] (a jar entry's last path segment) is a Skiko native, its
 * `.sha256`, or the Windows-only ICU data, that [os] / [arch] never loads.
 * The uber jar drops them: `skiko-awt-runtime-all` carries every platform's.
 */
internal fun isForeignSkikoNative(
    fileName: String,
    os: OS = currentOS,
    arch: Arch = currentArch,
): Boolean {
    val name = fileName.removeSuffix(".sha256")
    if (name == SKIKO_ICU_DATA) return os != OS.Windows
    if (!SKIKO_NATIVE_ENTRY.matches(name)) return false
    val own =
        when (os) {
            OS.MacOS -> "libskiko-macos-${arch.id}.dylib"
            OS.Windows -> "skiko-windows-${arch.id}.dll"
            OS.Linux -> "libskiko-linux-${arch.id}.so"
        }
    return name != own
}

private fun unpackSkikoForCurrentOS(
    sourceJar: File,
    skikoDir: File,
    fileOperations: FileSystemOperations,
): List<File> {
    val entriesToUnpack =
        when (currentOS) {
            OS.MacOS -> setOf("libskiko-macos-${currentArch.id}.dylib")
            OS.Windows -> setOf("skiko-windows-${currentArch.id}.dll", "icudtl.dat")
            OS.Linux -> setOf("libskiko-linux-${currentArch.id}.so")
        }

    // output files: unpacked libs, corresponding .sha256 files, and target jar
    val outputFiles = ArrayList<File>(entriesToUnpack.size * 2 + 1)
    val targetJar = skikoDir.resolve(sourceJar.name)
    outputFiles.add(targetJar)

    fileOperations.clearDirs(skikoDir)
    transformJar(sourceJar, targetJar) { entry, zin, zout ->
        // check both entry or entry.sha256, using filename part to handle subdirectory paths
        val entryFileName = entry.name.substringAfterLast("/").removeSuffix(".sha256")
        if (entryFileName in entriesToUnpack) {
            val unpackedFile = skikoDir.resolve(entry.name.substringAfterLast("/"))
            zin.copyTo(unpackedFile)
            outputFiles.add(unpackedFile)
        } else if (!SKIKO_NATIVE_ENTRY.matches(entryFileName)) {
            // Other platforms' natives (the `-all` jar, or an uber jar built from it) are dropped:
            // dead weight, and binaries the notarization / signing pass would have to handle.
            copyZipEntry(entry, zin, zout)
        }
    }
    return outputFiles
}
