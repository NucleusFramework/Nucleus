package dev.nucleusframework.desktop.application.internal.analyzer

import dev.nucleusframework.desktop.application.internal.jarRuntimeVersion
import dev.nucleusframework.desktop.application.internal.openVersionedJar
import dev.nucleusframework.desktop.application.internal.versionedClassEntries
import dev.nucleusframework.desktop.application.internal.analyzer.detectors.ClassForNameDetector
import dev.nucleusframework.desktop.application.internal.analyzer.detectors.ClassReferenceCollector
import dev.nucleusframework.desktop.application.internal.analyzer.detectors.JarResourceDetector
import dev.nucleusframework.desktop.application.internal.analyzer.detectors.KotlinSerializableDetector
import dev.nucleusframework.desktop.application.internal.analyzer.detectors.MethodHandleDetector
import dev.nucleusframework.desktop.application.internal.analyzer.detectors.NativeMethodDetector
import dev.nucleusframework.desktop.application.internal.analyzer.detectors.OrphanProjectClassDetector
import dev.nucleusframework.desktop.application.internal.analyzer.detectors.ProjectClassFact
import dev.nucleusframework.desktop.application.internal.analyzer.detectors.ProxyDetector
import dev.nucleusframework.desktop.application.internal.analyzer.detectors.ReflectionApiDetector
import dev.nucleusframework.desktop.application.internal.analyzer.detectors.ResourceAccessDetector
import dev.nucleusframework.desktop.application.internal.analyzer.detectors.ResourceBundleDetector
import dev.nucleusframework.desktop.application.internal.analyzer.detectors.ServiceLoaderDetector
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarFile

/**
 * Main entry point: scans one or more JARs / class directories and produces an [AnalysisResult].
 *
 * When [detectOrphanProjectClasses] or [reflectionForProjectClasses] is enabled, a single
 * classpath walk also collects type-use references and project class header facts, then
 * runs [OrphanProjectClassDetector] — no second JAR pass (#441).
 */
public object BytecodeAnalyzer {
    /**
     * Analyzes a single JAR file.
     *
     * @param targetJavaVersion the feature version of the JDK the image is built with. A
     *   multi-release JAR is read as that JDK sees it: each class from the highest
     *   `META-INF/versions/N` that applies, else the base entry. Null reads the base entries only.
     */
    public fun analyzeJar(
        jarPath: File,
        targetJavaVersion: Int? = null,
    ): AnalysisResult =
        analyzeJarInternal(jarPath, collectReferences = false, jarRuntimeVersion(targetJavaVersion)).toResult()

    /**
     * Analyzes a directory of compiled .class files (e.g. build/classes/kotlin/jvm/main).
     */
    public fun analyzeClassDir(dir: File): AnalysisResult =
        analyzeClassDirInternal(
            dir = dir,
            collectReferences = false,
            collectProjectFacts = false,
        ).toResult()

    /**
     * Analyzes a classpath that may contain both JARs and class directories.
     *
     * @param projectClassDirs the app's own class output dirs (must not include dependency JARs).
     *   Used only when orphan / all-project registration is enabled.
     * @param detectOrphanProjectClasses register public no-arg `<init>` for project classes that
     *   no bytecode references (default path for Room `_Impl` and friends).
     * @param reflectionForProjectClasses sledgehammer: register every project class with a
     *   public no-arg ctor. When true, takes precedence over the orphan rule (same registrations
     *   are a superset).
     * @param targetJavaVersion the feature version of the JDK native-image runs on; multi-release
     *   JARs are read for it (see [analyzeJar]). Required, so no caller falls back to base classes.
     */
    public fun analyzeClasspath(
        files: Iterable<File>,
        projectClassDirs: Collection<File> = emptyList(),
        detectOrphanProjectClasses: Boolean = false,
        reflectionForProjectClasses: Boolean = false,
        targetJavaVersion: Int,
    ): AnalysisResult {
        val version = jarRuntimeVersion(targetJavaVersion)
        val needProjectFacts = detectOrphanProjectClasses || reflectionForProjectClasses
        val needReferences = detectOrphanProjectClasses // all-project path does not need refs
        if (!needProjectFacts) {
            return analyzeClasspathLegacy(files, version)
        }

        val projectDirSet =
            projectClassDirs
                .filter { it.isDirectory && it.exists() }
                .map { it.canonicalFile }
                .toSet()

        val allReferenced = mutableSetOf<String>()
        val appReferenced = mutableSetOf<String>()
        val projectFacts = mutableListOf<ProjectClassFact>()
        val scannedProjectDirs = mutableSetOf<File>()
        var merged = AnalysisResult()

        for (file in files) {
            when {
                file.isDirectory && file.exists() -> {
                    val canonical = file.canonicalFile
                    val isProject = canonical.isWithinAny(projectDirSet)
                    val partial =
                        analyzeClassDirInternal(
                            dir = file,
                            collectReferences = needReferences,
                            collectProjectFacts = isProject,
                        )
                    merged += partial.toResult()
                    if (needReferences) {
                        allReferenced += partial.referencedTypes
                        if (isProject) {
                            appReferenced += partial.referencedTypes
                        }
                    }
                    if (isProject) {
                        projectFacts += partial.projectFacts
                        scannedProjectDirs += canonical
                    }
                }
                file.isFile && file.name.endsWith(".jar") && file.exists() -> {
                    val partial = analyzeJarInternal(file, collectReferences = needReferences, version)
                    merged += partial.toResult()
                    if (needReferences) {
                        allReferenced += partial.referencedTypes
                    }
                }
            }
        }

        // Project dirs not already present on the runtime classpath (unusual, but cheap)
        for (projectDir in projectDirSet - scannedProjectDirs) {
            val partial =
                analyzeClassDirInternal(
                    dir = projectDir,
                    collectReferences = true,
                    collectProjectFacts = true,
                )
            merged += partial.toResult()
            allReferenced += partial.referencedTypes
            appReferenced += partial.referencedTypes
            projectFacts += partial.projectFacts
        }

        val projectEntries =
            when {
                reflectionForProjectClasses -> OrphanProjectClassDetector.detectAll(projectFacts)
                detectOrphanProjectClasses ->
                    OrphanProjectClassDetector.detect(
                        projectFacts = projectFacts,
                        classpathReferencedTypes = allReferenced,
                        appReferencedTypes = appReferenced,
                    )
                else -> emptySet()
            }

        return merged.copy(projectClassEntries = projectEntries)
    }

    /**
     * Analyzes multiple JARs and merges results.
     */
    public fun analyzeJars(jarPaths: List<File>): AnalysisResult {
        var merged = AnalysisResult()
        for (jar in jarPaths) {
            merged = merged + analyzeJar(jar)
        }
        return merged
    }

    private fun analyzeClasspathLegacy(
        files: Iterable<File>,
        version: Runtime.Version,
    ): AnalysisResult {
        var merged = AnalysisResult()
        for (file in files) {
            merged = merged +
                when {
                    file.isDirectory -> analyzeClassDir(file)
                    file.isFile && file.name.endsWith(".jar") ->
                        analyzeJarInternal(file, collectReferences = false, version).toResult()
                    else -> continue
                }
        }
        return merged
    }

    private data class PartialScan(
        val reflectionEntries: Set<ReflectionEntry> = emptySet(),
        val jniEntries: Set<JniEntry> = emptySet(),
        val resourcePatterns: Set<ResourcePattern> = emptySet(),
        val serviceLoaderEntries: Set<ReflectionEntry> = emptySet(),
        val referencedTypes: Set<String> = emptySet(),
        val projectFacts: List<ProjectClassFact> = emptyList(),
    ) {
        fun toResult(): AnalysisResult =
            AnalysisResult(
                reflectionEntries = reflectionEntries,
                jniEntries = jniEntries,
                resourcePatterns = resourcePatterns,
                serviceLoaderEntries = serviceLoaderEntries,
            )
    }

    private fun analyzeJarInternal(
        jarPath: File,
        collectReferences: Boolean,
        version: Runtime.Version,
    ): PartialScan {
        if (!jarPath.exists() || !jarPath.name.endsWith(".jar")) {
            return PartialScan()
        }

        val scan = JarScan()
        try {
            // Opened for the target JDK so that versionedStream() resolves each class of a
            // multi-release JAR to the copy native-image compiles: a base class can declare
            // natives its JDK 25 replacement no longer has (LWJGL's Upcalls.shutdown()), and
            // registering a missing method fails the image build.
            openVersionedJar(jarPath, version).use { jar ->
                val serviceResult = ServiceLoaderDetector.detect(jar)
                scan.serviceLoaderEntries.addAll(serviceResult.reflectionEntries)
                scan.resourcePatterns.addAll(serviceResult.resourcePatterns)
                scan.resourcePatterns.addAll(JarResourceDetector.detect(jar))

                for (entry in jar.versionedClassEntries()) {
                    val classBytes = readClassEntry(jar, entry) ?: continue
                    scan.addClass(entry.name.removeSuffix(".class"), classBytes, collectReferences)
                }

            }
        } catch (_: Exception) {
            // Corrupt JAR — return whatever was collected
        }

        finishJniEntries(
            fieldTypes = scan.jniFieldTypes,
            referencedTypes = scan.jniReferencedTypes,
            superclassTypes = scan.jniSuperclassTypes,
            classBytesIndex = scan.classBytesIndex,
            jniEntries = scan.jniEntries,
        )

        return PartialScan(
            reflectionEntries = scan.reflectionEntries,
            jniEntries = scan.jniEntries,
            resourcePatterns = scan.resourcePatterns,
            serviceLoaderEntries = scan.serviceLoaderEntries,
            referencedTypes = scan.referencedTypes,
        )
    }

    /** Mutable accumulators of a single JAR scan. */
    private class JarScan {
        val jniEntries = mutableSetOf<JniEntry>()
        val reflectionEntries = mutableSetOf<ReflectionEntry>()
        val resourcePatterns = mutableSetOf<ResourcePattern>()
        val serviceLoaderEntries = mutableSetOf<ReflectionEntry>()
        val jniReferencedTypes = mutableSetOf<String>()
        val jniFieldTypes = mutableSetOf<String>()
        val jniSuperclassTypes = mutableSetOf<String>()
        val classBytesIndex = mutableMapOf<String, ByteArray>()
        val referencedTypes = mutableSetOf<String>()

        fun addClass(
            internalName: String,
            classBytes: ByteArray,
            collectReferences: Boolean,
        ) {
            classBytesIndex[internalName] = classBytes
            try {
                val nativeResult = NativeMethodDetector.detectWithReferences(classBytes)
                jniEntries.addAll(nativeResult.jniEntries)
                jniReferencedTypes.addAll(nativeResult.referencedTypes)
                jniFieldTypes.addAll(nativeResult.jniClassFieldTypes)
                nativeResult.superclassType?.let { jniSuperclassTypes.add(it) }

                analyzeClassBytes(classBytes, reflectionEntries, resourcePatterns)
                if (collectReferences) {
                    // Nest-internal edges (Outer$Nested → Outer) must not hide Room
                    // orphans; see OrphanProjectClassDetector.addExternalReferences.
                    OrphanProjectClassDetector.addExternalReferences(
                        sourceFqcn = internalName.replace('/', '.'),
                        refs = ClassReferenceCollector.collect(classBytes),
                        into = referencedTypes,
                    )
                }
            } catch (_: IllegalArgumentException) {
                // ASM does not support this class file version (e.g. JDK 25+) — skip
            }
        }
    }

    private fun analyzeClassDirInternal(
        dir: File,
        collectReferences: Boolean,
        collectProjectFacts: Boolean,
    ): PartialScan {
        if (!dir.exists() || !dir.isDirectory) return PartialScan()

        val jniEntries = mutableSetOf<JniEntry>()
        val reflectionEntries = mutableSetOf<ReflectionEntry>()
        val resourcePatterns = mutableSetOf<ResourcePattern>()
        val serviceLoaderEntries = mutableSetOf<ReflectionEntry>()
        val jniReferencedTypes = mutableSetOf<String>()
        val jniFieldTypes = mutableSetOf<String>()
        val jniSuperclassTypes = mutableSetOf<String>()
        val classBytesIndex = mutableMapOf<String, ByteArray>()
        val referencedTypes = mutableSetOf<String>()
        val projectFacts = mutableListOf<ProjectClassFact>()

        val servicesDir = File(dir, "META-INF/services")
        if (servicesDir.isDirectory) {
            servicesDir.listFiles()?.filter { it.isFile }?.forEach { serviceFile ->
                val serviceName = serviceFile.name
                resourcePatterns.add(ResourcePattern(glob = "META-INF/services/$serviceName"))
                val implementations =
                    serviceFile
                        .readLines()
                        .map { it.substringBefore('#').trim() }
                        .filter { it.isNotEmpty() }
                for (impl in implementations) {
                    serviceLoaderEntries.add(
                        ReflectionEntry(
                            type = impl,
                            methods = setOf(MethodSignature("<init>", emptyList())),
                        ),
                    )
                }
            }
        }

        dir
            .walkTopDown()
            .filter { it.isFile && it.extension == "class" }
            .forEach { classFile ->
                val classBytes =
                    try {
                        classFile.readBytes()
                    } catch (_: Exception) {
                        return@forEach
                    }

                val relativePath =
                    classFile
                        .relativeTo(dir)
                        .path
                        .removeSuffix(".class")
                        .replace('\\', '/')
                classBytesIndex[relativePath] = classBytes

                try {
                    val nativeResult = NativeMethodDetector.detectWithReferences(classBytes)
                    jniEntries.addAll(nativeResult.jniEntries)
                    jniReferencedTypes.addAll(nativeResult.referencedTypes)
                    jniFieldTypes.addAll(nativeResult.jniClassFieldTypes)
                    nativeResult.superclassType?.let { jniSuperclassTypes.add(it) }

                    analyzeClassBytes(classBytes, reflectionEntries, resourcePatterns)
                    if (collectReferences) {
                        OrphanProjectClassDetector.addExternalReferences(
                            sourceFqcn = relativePath.replace('/', '.'),
                            refs = ClassReferenceCollector.collect(classBytes),
                            into = referencedTypes,
                        )
                    }
                    if (collectProjectFacts) {
                        OrphanProjectClassDetector.inspect(classBytes)?.let { projectFacts.add(it) }
                    }
                } catch (_: IllegalArgumentException) {
                    // ASM does not support this class file version (e.g. JDK 25+) — skip
                }
            }

        finishJniEntries(
            fieldTypes = jniFieldTypes,
            referencedTypes = jniReferencedTypes,
            superclassTypes = jniSuperclassTypes,
            classBytesIndex = classBytesIndex,
            jniEntries = jniEntries,
        )

        return PartialScan(
            reflectionEntries = reflectionEntries,
            jniEntries = jniEntries,
            resourcePatterns = resourcePatterns,
            serviceLoaderEntries = serviceLoaderEntries,
            referencedTypes = referencedTypes,
            projectFacts = projectFacts,
        )
    }

    /**
     * Turns the per-class native-method results of one JAR or class directory into its JNI
     * entries: callback types reached from JNI classes, the full member lists of those classes,
     * and a bare entry for every type in a native signature.
     *
     * GraalVM word types are dropped last, whichever of those routes added them. A `@CStruct`
     * interface is a word-sized pointer, not an object, and registering one for JNI crashes
     * native-image's points-to analysis ("Should not reach here: This method should never be
     * called"). They can arrive through a nested-class expansion, a field or a native signature.
     */
    private fun finishJniEntries(
        fieldTypes: Set<String>,
        referencedTypes: Set<String>,
        superclassTypes: Set<String>,
        classBytesIndex: Map<String, ByteArray>,
        jniEntries: MutableSet<JniEntry>,
    ) {
        resolveJniCallbackTypes(fieldTypes + referencedTypes + superclassTypes, classBytesIndex, jniEntries)
        enrichJniClassEntries(classBytesIndex, jniEntries)
        for (refType in referencedTypes) {
            if (jniEntries.none { it.type == refType }) {
                jniEntries.add(JniEntry(type = refType))
            }
        }
        jniEntries.removeAll { NativeMethodDetector.isGraalvmWordType(it.type.replace('.', '/'), classBytesIndex) }
    }

    private fun resolveJniCallbackTypes(
        callbackCandidates: Set<String>,
        classBytesIndex: Map<String, ByteArray>,
        jniEntries: MutableSet<JniEntry>,
    ) {
        val expandedCandidates = mutableSetOf<String>()
        expandedCandidates.addAll(callbackCandidates)

        for (typeName in callbackCandidates) {
            val internalPrefix = typeName.replace('.', '/') + "$"
            for (key in classBytesIndex.keys) {
                if (key.startsWith(internalPrefix)) {
                    expandedCandidates.add(key.replace('/', '.'))
                }
            }
        }

        for (typeName in expandedCandidates) {
            val callbackEntry = resolvableCallbackEntry(typeName, classBytesIndex, jniEntries) ?: continue
            jniEntries.removeAll { it.type == typeName }
            jniEntries.add(callbackEntry)
        }
    }

    private fun enrichJniClassEntries(
        classBytesIndex: Map<String, ByteArray>,
        jniEntries: MutableSet<JniEntry>,
    ) {
        val nativeClassTypes =
            jniEntries
                .filter { it.methods.isNotEmpty() && !it.jniAccessible }
                .map { it.type }
                .toList()

        for (typeName in nativeClassTypes) {
            val internalName = typeName.replace('.', '/')
            val fullEntry = classBytesIndex[internalName]?.let(::extractJniCallbackEntryOrNull) ?: continue

            val existingEntry = jniEntries.first { it.type == typeName }
            val mergedMethods = existingEntry.methods + fullEntry.methods
            val mergedFields = fullEntry.fields

            jniEntries.remove(existingEntry)
            jniEntries.add(
                JniEntry(
                    type = typeName,
                    methods = mergedMethods,
                    fields = mergedFields,
                    jniAccessible = true,
                ),
            )
        }
    }

    private fun analyzeClassBytes(
        classBytes: ByteArray,
        reflectionEntries: MutableSet<ReflectionEntry>,
        resourcePatterns: MutableSet<ResourcePattern>,
    ) {
        reflectionEntries.addAll(ClassForNameDetector.detect(classBytes))
        reflectionEntries.addAll(ReflectionApiDetector.detect(classBytes))
        resourcePatterns.addAll(ResourceBundleDetector.detect(classBytes))
        resourcePatterns.addAll(ResourceAccessDetector.detect(classBytes))
        reflectionEntries.addAll(MethodHandleDetector.detect(classBytes))
        reflectionEntries.addAll(ProxyDetector.detect(classBytes))
        reflectionEntries.addAll(KotlinSerializableDetector.detect(classBytes))
    }
}

private fun File.isWithinAny(dirs: Set<File>): Boolean =
    dirs.any { dir -> this == dir || toPath().startsWith(dir.toPath()) }

/** Bytes of a class entry, or null when it cannot be read. */
private fun readClassEntry(
    jar: JarFile,
    entry: JarEntry,
): ByteArray? =
    try {
        jar.getInputStream(entry).use { it.readBytes() }
    } catch (_: Exception) {
        null
    }

/** Null when ASM does not support the class file version. */
private fun extractJniCallbackEntryOrNull(classBytes: ByteArray): JniEntry? =
    try {
        NativeMethodDetector.extractJniCallbackEntry(classBytes)
    } catch (_: IllegalArgumentException) {
        null
    }

/**
 * The JNI callback entry to register for [typeName], or null when it is a JDK type, already has
 * native methods registered, is not on the scanned classpath, or exposes no methods or fields.
 */
private fun resolvableCallbackEntry(
    typeName: String,
    classBytesIndex: Map<String, ByteArray>,
    jniEntries: Set<JniEntry>,
): JniEntry? {
    if (typeName.startsWith("java.") || typeName.startsWith("javax.")) return null
    if (jniEntries.any { it.type == typeName && it.methods.isNotEmpty() }) return null
    val classBytes = classBytesIndex[typeName.replace('.', '/')] ?: return null
    return extractJniCallbackEntryOrNull(classBytes)?.takeIf { it.methods.isNotEmpty() || it.fields.isNotEmpty() }
}
