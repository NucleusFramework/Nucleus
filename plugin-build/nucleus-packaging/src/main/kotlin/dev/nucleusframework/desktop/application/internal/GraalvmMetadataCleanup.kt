@file:Suppress("TooManyFunctions")

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.packaging.GraalvmMetadataCleanupRequest
import dev.nucleusframework.packaging.GraalvmMetadataCleanupResult
import dev.nucleusframework.packaging.NucleusLogger
import java.io.File
import java.util.Properties
import java.util.jar.JarEntry
import java.util.jar.JarFile

private val TYPE_SECTIONS = listOf("reflection", "jni")
private val TYPE_SECTIONS_WITH_SERIALIZATION = listOf("reflection", "jni", "serialization")
private val ALL_CLEANUP_SECTIONS = listOf("reflection", "jni", "resources", "bundles", "serialization")

/**
 * Groovy-free implementation of `cleanupGraalvmMetadata`, removing entries from a project's manual
 * `reachability-metadata.json` that are already covered by L1/L2/L3/static baselines or are
 * Kotlin agent phantoms, and reporting (or optionally pruning) unresolvable types.
 */
internal object GraalvmMetadataCleanup {
    fun run(
        request: GraalvmMetadataCleanupRequest,
        logger: NucleusLogger,
    ): GraalvmMetadataCleanupResult {
        val targetFile = File(request.configDir, "reachability-metadata.json")
        if (!targetFile.exists()) {
            logger.lifecycle("No reachability-metadata.json found in ${request.configDir} — nothing to clean up")
            return GraalvmMetadataCleanupResult(targetFile = targetFile, dryRun = request.dryRun)
        }

        if (request.dryRun) {
            logger.lifecycle("Dry run — will not rewrite $targetFile")
        }

        val baseline = collectBaseline(request, logger)

        @Suppress("UNCHECKED_CAST")
        val targetRoot = CoreJson.parse(targetFile.readText()) as MutableMap<String, Any?>

        val report = CleanupReport()
        removeBaselineCovered(targetRoot, baseline, report)

        val classIndex = buildClasspathClassIndex(request.runtimeClasspath, request.targetJavaVersion)
        logger.lifecycle("Classpath class index: ${classIndex.size} types")
        for (section in TYPE_SECTIONS_WITH_SERIALIZATION) {
            @Suppress("UNCHECKED_CAST")
            val targetArray = targetRoot[section] as? MutableList<Map<String, Any?>> ?: continue
            targetArray.removeAll { projectEntry ->
                val disposition =
                    classifyUnresolvableEntry(
                        projectEntry,
                        classIndex,
                        request.exactReachabilityPackages,
                        request.removeUnresolvable,
                    )
                report.recordDisposition(disposition, section, projectEntry)
            }
        }

        report.recordKept(targetRoot)

        if (report.totalRemoved > 0) {
            for (section in ALL_CLEANUP_SECTIONS) {
                val arr = targetRoot[section] as? List<*>
                if (arr != null && arr.isEmpty()) {
                    targetRoot.remove(section)
                }
            }
            if (!request.dryRun) {
                targetFile.writeText(CoreJson.toPrettyJson(targetRoot) + "\n")
            }
        }

        logOutcome(report, request, targetFile, logger)
        return GraalvmMetadataCleanupResult(
            targetFile = targetFile,
            dryRun = request.dryRun,
            baselineRemoved = report.baselineRemoved,
            unresolvableRemoved = report.unresolvableRemoved,
            agentNoiseRemoved = report.agentNoiseRemoved,
            unresolvableKept = report.unresolvableReported,
            unresolvableExactProtected = report.unresolvableProtected,
            keptResolvable = report.keptResolvable,
        )
    }

    private fun collectBaseline(
        request: GraalvmMetadataCleanupRequest,
        logger: NucleusLogger,
    ): CleanupBaseline {
        val baseline = CleanupBaseline()

        var l1Count = 0
        for (file in request.runtimeClasspath) {
            if (file.exists() && file.name.endsWith(".jar")) {
                l1Count += baseline.collectFromJar(file)
            }
        }

        var l2Count = 0
        for (dir in request.metadataRepoDirs) {
            if (dir.isDirectory) {
                l2Count += baseline.collectRepositoryDir(dir)
            }
        }

        var l3Count = 0
        val internalOs =
            when (request.targetOs.id) {
                "windows" -> OS.Windows
                "macos" -> OS.MacOS
                else -> OS.Linux
            }
        val resourcePath = NucleusBundledResources.platformGraalvmMetadataFor(internalOs)
        val stream = GraalvmMetadataCleanup::class.java.classLoader.getResourceAsStream(resourcePath)
        if (stream != null) {
            l3Count = baseline.collect(stream.bufferedReader().use { it.readText() })
        }

        var staticCount = 0
        for (dir in request.staticAnalysisDirs) {
            val staticFile = if (dir.isDirectory) File(dir, "reachability-metadata.json") else dir
            if (staticFile.exists() && staticFile.name.endsWith(".json")) {
                staticCount = baseline.collect(staticFile.readText())
            }
        }

        val mc = request.mainClass
        if (!mc.isNullOrBlank()) {
            baseline.addMainClass(mc)
        }

        logger.lifecycle(
            "Metadata baseline: L1=$l1Count types, L2=$l2Count types, " +
                "L3=$l3Count types, static=$staticCount types, " +
                "${baseline.includeResourcePatternCount} resource patterns",
        )
        return baseline
    }

    private fun removeBaselineCovered(
        targetRoot: MutableMap<String, Any?>,
        baseline: CleanupBaseline,
        report: CleanupReport,
    ) {
        for (projectSection in TYPE_SECTIONS) {
            @Suppress("UNCHECKED_CAST")
            val targetArray = targetRoot[projectSection] as? MutableList<Map<String, Any?>> ?: continue
            val before = targetArray.size
            targetArray.removeAll { projectEntry ->
                val label = baseline.coverageLabel(projectSection, projectEntry)
                if (label != null) report.lines.add("  [removed/baseline] $label")
                label != null
            }
            report.baselineRemoved += before - targetArray.size
        }

        @Suppress("UNCHECKED_CAST")
        val targetResources = targetRoot["resources"] as? MutableList<Map<String, Any?>>
        if (targetResources != null) {
            val before = targetResources.size
            targetResources.removeAll { entry ->
                val covered = baseline.isResourceEntryCovered(entry)
                if (covered) {
                    val glob = entry["glob"] ?: entry["bundle"] ?: "?"
                    report.lines.add("  [removed/baseline] [resource] $glob")
                }
                covered
            }
            report.baselineRemoved += before - targetResources.size
        }
    }

    private fun logOutcome(
        report: CleanupReport,
        request: GraalvmMetadataCleanupRequest,
        targetFile: File,
        logger: NucleusLogger,
    ) {
        val totalRemoved = report.totalRemoved
        val protectedSuffix =
            if (report.unresolvableProtected > 0) ", ${report.unresolvableProtected} exact-protected" else ""
        val verb = if (request.dryRun) "Would remove" else "Removed"
        when {
            totalRemoved > 0 ->
                logger.lifecycle(
                    "$verb $totalRemoved entr${if (totalRemoved == 1) "y" else "ies"} " +
                        "(baseline=${report.baselineRemoved}, unresolvable=${report.unresolvableRemoved}, " +
                        "agent-noise=${report.agentNoiseRemoved}) from $targetFile",
                )
            report.unresolvableReported > 0 || report.unresolvableProtected > 0 -> {
                val hint =
                    if (!request.removeUnresolvable &&
                        report.unresolvableReported > 0 &&
                        !request.removeUnresolvableHint.isNullOrBlank()
                    ) {
                        " (${request.removeUnresolvableHint})"
                    } else {
                        ""
                    }
                logger.lifecycle(
                    "No baseline-redundant entries — " +
                        "${report.unresolvableReported} unresolvable kept" +
                        protectedSuffix +
                        hint,
                )
            }
            else ->
                logger.lifecycle("No redundant or unresolvable entries — manual config is already clean")
        }

        if (report.lines.isNotEmpty()) {
            logger.lifecycle("Disposition (${report.lines.size}):")
            report.lines.forEach { logger.lifecycle(it) }
        }
        logger.lifecycle(
            "Summary: removed=$totalRemoved " +
                "(baseline=${report.baselineRemoved}, unresolvable=${report.unresolvableRemoved}, " +
                "agent-noise=${report.agentNoiseRemoved}), " +
                "unresolvable/kept=${report.unresolvableReported}, " +
                "unresolvable/exact-protected=${report.unresolvableProtected}, " +
                "kept=${report.keptResolvable}",
        )
    }
}

private class CleanupReport {
    val lines = mutableListOf<String>()
    private val classifiedUnresolvableKeys = mutableSetOf<String>()

    var baselineRemoved = 0
    var unresolvableRemoved = 0
    var unresolvableReported = 0
    var unresolvableProtected = 0
    var agentNoiseRemoved = 0
    var keptResolvable = 0

    val totalRemoved: Int
        get() = baselineRemoved + unresolvableRemoved + agentNoiseRemoved

    fun recordDisposition(
        disposition: UnresolvableDisposition,
        section: String,
        projectEntry: Map<String, Any?>,
    ): Boolean =
        when (disposition) {
            UnresolvableDisposition.RESOLVABLE -> false
            UnresolvableDisposition.AGENT_NOISE -> {
                lines.add(formatDispositionLine("removed/agent-noise", section, projectEntry))
                agentNoiseRemoved++
                true
            }
            UnresolvableDisposition.REMOVE -> {
                lines.add(formatDispositionLine("removed/unresolvable", section, projectEntry))
                unresolvableRemoved++
                true
            }
            UnresolvableDisposition.REPORT -> {
                lines.add(formatDispositionLine("unresolvable/kept", section, projectEntry))
                classifiedUnresolvableKeys.add("$section|${entryDisplayName(projectEntry)}")
                unresolvableReported++
                false
            }
            UnresolvableDisposition.PROTECT -> {
                lines.add(formatDispositionLine("unresolvable/exact-protected", section, projectEntry))
                classifiedUnresolvableKeys.add("$section|${entryDisplayName(projectEntry)}")
                unresolvableProtected++
                false
            }
        }

    fun recordKept(targetRoot: Map<String, Any?>) {
        for (section in TYPE_SECTIONS_WITH_SERIALIZATION) {
            @Suppress("UNCHECKED_CAST")
            val arr = targetRoot[section] as? List<Map<String, Any?>> ?: continue
            arr
                .filter { "$section|${entryDisplayName(it)}" !in classifiedUnresolvableKeys }
                .forEach { entry ->
                    lines.add(formatDispositionLine("kept", section, entry))
                    keptResolvable++
                }
        }
        @Suppress("UNCHECKED_CAST")
        val resArr = targetRoot["resources"] as? List<Map<String, Any?>>
        resArr?.forEach { entry ->
            val glob = entry["glob"] ?: entry["bundle"] ?: "?"
            lines.add("  [kept] [resource] $glob")
            keptResolvable++
        }
    }
}

@Suppress("TooManyFunctions")
private class CleanupBaseline {
    private val entries = mutableMapOf<String, MutableMap<String, MutableMap<String, Any?>>>()
    private val proxies = mutableSetOf<String>()
    private val resourceJsons = mutableSetOf<String>()
    private val resourceGlobs = mutableListOf<Pair<String?, String>>()
    private val includeResourcePatterns = mutableListOf<Regex>()

    val includeResourcePatternCount: Int
        get() = includeResourcePatterns.size

    private val typeCount: Int
        get() = entries.values.sumOf { it.size }

    fun collectFromJar(file: File): Int {
        var added = 0
        runCatching {
            JarFile(file).use { jar ->
                for (entry in jar.entries()) {
                    if (entry.name.startsWith(NATIVE_IMAGE_META_INF)) {
                        added += collectFromJarEntry(jar, entry)
                    }
                }
            }
        }
        return added
    }

    private fun collectFromJarEntry(
        jar: JarFile,
        entry: JarEntry,
    ): Int {
        if (entry.name.endsWith("reachability-metadata.json")) {
            return collect(jar.getInputStream(entry).bufferedReader().readText())
        }
        if (entry.name.endsWith("native-image.properties")) {
            val props = Properties()
            jar.getInputStream(entry).use { props.load(it) }
            val args = props.getProperty("Args") ?: return 0
            val regex = Regex("""-H:IncludeResources=(\S+)""")
            for (match in regex.findAll(args)) {
                runCatching { includeResourcePatterns.add(Regex(match.groupValues[1])) }
            }
        }
        return 0
    }

    fun collectRepositoryDir(dir: File): Int {
        var added = 0
        val newFormatFile = File(dir, "reachability-metadata.json")
        if (newFormatFile.exists()) {
            added += collect(newFormatFile.readText())
        }
        for (oldFile in listOf("reflect-config.json", "jni-config.json")) {
            val f = File(dir, oldFile)
            if (f.exists()) {
                val section = if (oldFile.startsWith("reflect")) "reflection" else "jni"
                added += collectLegacyTypeConfig(f, section)
            }
        }
        val resFile = File(dir, "resource-config.json")
        if (resFile.exists()) {
            collectLegacyResourceConfig(resFile)
        }
        return added
    }

    private fun collectLegacyTypeConfig(
        file: File,
        section: String,
    ): Int {
        @Suppress("UNCHECKED_CAST")
        val sectionEntries = CoreJson.parse(file.readText()) as? List<Map<String, Any?>> ?: return 0
        val sectionMap = entries.getOrPut(section) { mutableMapOf() }
        var added = 0
        for (e in sectionEntries) {
            val typeName = e["type"] as? String ?: continue
            val existing = sectionMap[typeName]
            if (existing == null) {
                sectionMap[typeName] = e.toMutableMap()
                added++
            } else {
                mergeTypeEntryInto(e, existing)
            }
        }
        return added
    }

    private fun collectLegacyResourceConfig(file: File) {
        @Suppress("UNCHECKED_CAST")
        val resRoot = CoreJson.parse(file.readText()) as? Map<String, Any?>

        @Suppress("UNCHECKED_CAST")
        val resources = resRoot?.get("resources") as? Map<String, Any?>

        @Suppress("UNCHECKED_CAST")
        val includes = resources?.get("includes") as? List<Map<String, Any?>>
        includes?.forEach { inc ->
            val pattern = inc["pattern"] as? String
            if (pattern != null) {
                resourceGlobs.add(Pair(null, pattern))
                resourceJsons.add(CoreJson.toJson(mapOf("glob" to pattern)))
            }
        }
    }

    fun collect(jsonText: String): Int {
        val before = typeCount
        collectInto(jsonText)
        return typeCount - before
    }

    private fun collectInto(jsonText: String) {
        @Suppress("UNCHECKED_CAST")
        val root = CoreJson.parse(jsonText) as? Map<String, Any?> ?: return

        for (section in TYPE_SECTIONS) {
            @Suppress("UNCHECKED_CAST")
            val sectionEntries = root[section] as? List<Map<String, Any?>> ?: continue
            val sectionMap = entries.getOrPut(section) { mutableMapOf() }
            for (e in sectionEntries) {
                val pk = proxyKey(e)
                val typeName = e["type"] as? String
                when {
                    pk != null -> proxies.add(pk)
                    typeName != null -> {
                        val existing = sectionMap[typeName]
                        if (existing == null) {
                            sectionMap[typeName] = e.toMutableMap()
                        } else {
                            mergeTypeEntryInto(e, existing)
                        }
                    }
                }
            }
        }

        @Suppress("UNCHECKED_CAST")
        val resources = root["resources"] as? List<Map<String, Any?>> ?: return
        for (e in resources) {
            resourceJsons.add(CoreJson.toJson(e))
            val glob = e["glob"] as? String
            if (glob != null) {
                val module = e["module"] as? String
                resourceGlobs.add(Pair(module, glob))
            }
        }
    }

    fun addMainClass(mainClass: String) {
        val reflectionMap = entries.getOrPut("reflection") { mutableMapOf() }
        val mainClassEntry =
            mutableMapOf<String, Any?>(
                "type" to mainClass,
                "jniAccessible" to true,
                "methods" to
                    listOf(
                        mapOf("name" to "main", "parameterTypes" to listOf("java.lang.String[]")),
                    ),
            )
        val existing = reflectionMap[mainClass]
        if (existing == null) {
            reflectionMap[mainClass] = mainClassEntry
        } else {
            mergeTypeEntryInto(mainClassEntry, existing)
        }
    }

    fun coverageLabel(
        projectSection: String,
        projectEntry: Map<String, Any?>,
    ): String? {
        val pk = proxyKey(projectEntry)
        if (pk != null) {
            return if (pk in proxies) "[$projectSection proxy] $pk" else null
        }

        val typeName = projectEntry["type"] as? String ?: return null

        val coveringSection =
            TYPE_SECTIONS.firstOrNull { baselineSection ->
                val libEntry = entries[baselineSection]?.get(typeName)
                libEntry != null && libraryCoversProjectEntry(libEntry, projectEntry)
            }
        val label =
            when {
                coveringSection != null -> {
                    val source =
                        if (coveringSection == projectSection) {
                            projectSection
                        } else {
                            "$projectSection via $coveringSection"
                        }
                    "[$source] $typeName"
                }
                typeName.endsWith("\$Companion") && hasSerializer(typeName.removeSuffix("\$Companion")) ->
                    "[$projectSection via parent] $typeName"
                else -> null
            }
        return label
    }

    private fun hasSerializer(parentType: String): Boolean =
        TYPE_SECTIONS.any { baselineSection ->
            @Suppress("UNCHECKED_CAST")
            val parentMethods = entries[baselineSection]?.get(parentType)?.get("methods") as? List<Map<String, Any?>>
            parentMethods?.any { it["name"] == "serializer" } == true
        }

    private fun mergeTypeEntryInto(
        source: Map<String, Any?>,
        target: MutableMap<String, Any?>,
    ) {
        val broadFlags =
            listOf(
                "allDeclaredFields",
                "allDeclaredMethods",
                "allDeclaredConstructors",
                "allPublicFields",
                "allPublicMethods",
                "allPublicConstructors",
                "unsafeAllocated",
                "jniAccessible",
            )
        for (flag in broadFlags) {
            if (source[flag] == true) target[flag] = true
        }

        for (memberKey in listOf("methods", "fields", "queriedMethods")) {
            @Suppress("UNCHECKED_CAST")
            val sourceMembers = source[memberKey] as? List<Map<String, Any?>> ?: continue

            @Suppress("UNCHECKED_CAST")
            val targetMembers =
                (target[memberKey] as? MutableList<Map<String, Any?>>)
                    ?: mutableListOf<Map<String, Any?>>().also { target[memberKey] = it }

            val existingSigs = targetMembers.map { sig(it) }.toMutableSet()
            for (m in sourceMembers) {
                val s = sig(m)
                if (s !in existingSigs) {
                    targetMembers.add(m)
                    existingSigs.add(s)
                }
            }
        }
    }

    private fun sig(obj: Map<String, Any?>): String {
        val name = (obj["name"] as? String).orEmpty()

        @Suppress("UNCHECKED_CAST")
        val params = (obj["parameterTypes"] as? List<String>)?.joinToString(",").orEmpty()
        return "$name($params)"
    }

    private fun libraryCoversProjectEntry(
        libEntry: Map<String, Any?>,
        projectEntry: Map<String, Any?>,
    ): Boolean {
        val broadFlags =
            listOf(
                "allDeclaredFields",
                "allDeclaredMethods",
                "allDeclaredConstructors",
                "allPublicFields",
                "allPublicMethods",
                "allPublicConstructors",
                "unsafeAllocated",
            )
        if (broadFlags.any { flag -> projectEntry[flag] == true && libEntry[flag] != true }) return false

        return listOf("methods", "fields", "queriedMethods").all { memberKey ->
            @Suppress("UNCHECKED_CAST")
            val projectMembers = projectEntry[memberKey] as? List<Map<String, Any?>>
            val allDeclaredKey = if (memberKey == "fields") "allDeclaredFields" else "allDeclaredMethods"

            @Suppress("UNCHECKED_CAST")
            val libMembers = libEntry[memberKey] as? List<Map<String, Any?>>
            when {
                projectMembers.isNullOrEmpty() -> true
                libEntry[allDeclaredKey] == true -> true
                libMembers == null -> false
                else -> {
                    val libSigs = libMembers.map { sig(it) }.toSet()
                    projectMembers.all { sig(it) in libSigs }
                }
            }
        }
    }

    fun isResourceEntryCovered(entry: Map<String, Any?>): Boolean {
        if (CoreJson.toJson(entry) in resourceJsons) return true

        val glob = entry["glob"] as? String ?: return false
        val module = entry["module"] as? String

        val matchedByGlob =
            resourceGlobs.any { (libModule, libGlob) ->
                val isWildcard = libGlob.contains('*') || libGlob.contains('?')
                module == libModule && (libGlob == glob || (isWildcard && globMatches(libGlob, glob)))
            }
        val matchedByInclude =
            module == null && includeResourcePatterns.any { it.matches(glob) }
        return matchedByGlob || matchedByInclude
    }

    private fun globMatches(
        pattern: String,
        path: String,
    ): Boolean {
        val regex =
            buildString {
                append("^")
                for (ch in pattern) {
                    when (ch) {
                        '*' -> append(".*")
                        '?' -> append(".")
                        '.', '(', ')', '[', ']', '{', '}', '\\', '^', '$', '|', '+' -> {
                            append("\\")
                            append(ch)
                        }
                        else -> append(ch)
                    }
                }
                append("$")
            }
        return runCatching { Regex(regex).matches(path) }.getOrDefault(false)
    }
}
