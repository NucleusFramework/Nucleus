// Cohesive set of small, pure resolvability helpers shared by the metadata tasks.
@file:Suppress("TooManyFunctions")

package dev.nucleusframework.desktop.application.internal

import java.io.File

/**
 * Prefixes treated as always resolvable without scanning the runtime classpath.
 * Covers the JDK and the classic `sun.*` / `com.sun.*` public trees that live in
 * the image runtime, not in application JARs.
 */
internal val JDK_TYPE_PREFIXES: List<String> =
    listOf(
        "java.",
        "javax.",
        "jdk.",
        "sun.",
        "com.sun.",
    )

private val JVM_PRIMITIVE_ARRAY_ELEMENT =
    setOf('Z', 'B', 'C', 'S', 'I', 'J', 'F', 'D')

private val JVM_PRIMITIVE_KEYWORDS =
    setOf("boolean", "byte", "char", "short", "int", "long", "float", "double", "void")

/**
 * What to do with a type entry during the resolvability pass of [CleanupGraalvmMetadataTask].
 *
 * Pure policy — no I/O, no logging. The task only partitions and prints.
 */
internal enum class UnresolvableDisposition {
    /** Type exists on the classpath (or is JDK/primitive). Leave alone. */
    RESOLVABLE,

    /** Missing type, outside exact packages, opt-in prune is off — keep and report. */
    REPORT,

    /**
     * Missing type under [exactReachabilityPackages]. Keep always: under exact mode a
     * registration for a non-existent class is what restores `ClassNotFoundException`
     * for optional-dependency probes.
     */
    PROTECT,

    /** Missing type, opt-in prune is on, not under exact packages — drop. */
    REMOVE,

    /**
     * Tracing-agent phantom for a Kotlin mapped type (`kotlin.Any`, `kotlin.Int`, …).
     * Always drop — these never exist as `.class` files and are never load-bearing.
     */
    AGENT_NOISE,
}

/**
 * Kotlin language types the GraalVM tracing agent records via negative `Class.forName`
 * of mapped types / collection interfaces. None of these have a `.class` on the
 * classpath (`kotlin.Int` → `int`/`Integer`, `kotlin.collections.List` → `java.util.List`).
 */
private val KOTLIN_AGENT_NOISE_EXACT =
    setOf(
        "kotlin.Any",
        "kotlin.Nothing",
        "kotlin.Boolean",
        "kotlin.Byte",
        "kotlin.Char",
        "kotlin.Short",
        "kotlin.Int",
        "kotlin.Long",
        "kotlin.Float",
        "kotlin.Double",
        "kotlin.Cloneable",
        "kotlin.Comparable",
        "kotlin.Annotation",
        "kotlin.Enum",
        "kotlin.Number",
        "kotlin.CharSequence",
        "kotlin.String",
        "kotlin.Throwable",
    )

/** Mapped `kotlin.collections.*` interfaces with no dedicated class file. */
private val KOTLIN_COLLECTIONS_AGENT_NOISE =
    setOf(
        "Collection",
        "List",
        "Map",
        "Set",
        "Iterable",
        "Iterator",
        "MutableCollection",
        "MutableList",
        "MutableMap",
        "MutableSet",
        "MutableIterable",
        "MutableIterator",
    )

/**
 * True when [typeName] is a known tracing-agent phantom for a Kotlin mapped type.
 * Only meaningful for types that already failed [isTypeResolvable] — real stdlib
 * classes (`kotlin.Unit`, `kotlin.coroutines.*`, …) resolve via the classpath.
 */
internal fun isKotlinAgentNoiseType(typeName: String): Boolean {
    val normalized = normalizeTypeForLookup(typeName) ?: return false
    if (normalized in KOTLIN_AGENT_NOISE_EXACT) return true
    if (normalized.startsWith("kotlin.Function")) {
        val suffix = normalized.removePrefix("kotlin.Function")
        if (suffix.isNotEmpty() && suffix.all { it.isDigit() }) return true
    }
    if (normalized.startsWith("kotlin.collections.")) {
        val simple = normalized.removePrefix("kotlin.collections.")
        if (simple in KOTLIN_COLLECTIONS_AGENT_NOISE) return true
    }
    return false
}

/** True when every type on [entry] is agent noise (proxies never are). */
internal fun isKotlinAgentNoiseEntry(entry: Map<String, Any?>): Boolean {
    if (proxyInterfaceNames(entry).isNotEmpty()) return false
    val typeName = typeNameOfEntry(entry) ?: return false
    return isKotlinAgentNoiseType(typeName)
}

/**
 * Classifies a reflection/jni/serialization entry for the resolvability pass.
 *
 * [exactPackages] is the DSL package list (`APP_PACKAGES` / `packages(...)`), not
 * “was this image built with exact mode”. Protection follows the configured scope so
 * cleanup never strips load-bearing negative lookups for apps that use exact mode on
 * the dev loop.
 *
 * Kotlin agent phantoms (`kotlin.Any`, …) always return [UnresolvableDisposition.AGENT_NOISE]
 * — they are never exact-protected and do not require `-P…removeUnresolvable`.
 */
internal fun classifyUnresolvableEntry(
    entry: Map<String, Any?>,
    classIndex: Set<String>,
    exactPackages: Collection<String>,
    removeUnresolvable: Boolean,
): UnresolvableDisposition {
    if (isEntryResolvable(entry, classIndex)) return UnresolvableDisposition.RESOLVABLE
    if (isKotlinAgentNoiseEntry(entry)) return UnresolvableDisposition.AGENT_NOISE
    if (isEntryProtectedByExactReachability(entry, exactPackages)) {
        return UnresolvableDisposition.PROTECT
    }
    return if (removeUnresolvable) {
        UnresolvableDisposition.REMOVE
    } else {
        UnresolvableDisposition.REPORT
    }
}

/** One-line log label for a classified entry: `[kind] [section] name`. */
internal fun formatDispositionLine(
    kind: String,
    section: String,
    entry: Map<String, Any?>,
): String = "  [$kind] [$section] ${entryDisplayName(entry)}"

/**
 * Scans classpath JARs and class directories for fully-qualified binary class names
 * (dots, `$` for nested types). Reads only entry names / file paths — no classloading,
 * so static initializers never run and no toolchain JVM is required.
 *
 * Multi-release JARs are read as a JDK of [targetJavaVersion] (the one native-image runs on)
 * reads them: a class that exists only under `META-INF/versions/N` with `N` above it is absent.
 */
internal fun buildClasspathClassIndex(
    files: Collection<File>,
    targetJavaVersion: Int,
): Set<String> {
    val version = jarRuntimeVersion(targetJavaVersion)
    val classes = mutableSetOf<String>()
    for (file in files) {
        if (!file.exists()) continue
        if (file.isDirectory) {
            indexClassDirectory(file, classes)
        } else if (file.name.endsWith(".jar")) {
            indexJar(file, version, classes)
        }
    }
    return classes
}

private fun indexClassDirectory(
    dir: File,
    classes: MutableSet<String>,
) {
    dir
        .walkTopDown()
        .filter { it.isFile && it.name.endsWith(".class") }
        .forEach { classFile ->
            val relative = classFile.relativeTo(dir).path.replace(File.separatorChar, '/')
            classNameFromClassPath(relative)?.let { classes.add(it) }
        }
}

private fun indexJar(
    file: File,
    version: Runtime.Version,
    classes: MutableSet<String>,
) {
    try {
        openVersionedJar(file, version).use { jar ->
            for (entry in jar.versionedClassEntries()) {
                classNameFromClassPath(entry.name)?.let { classes.add(it) }
            }
        }
    } catch (_: Exception) {
        // Skip unreadable JARs
    }
}

/**
 * Package names present on the classpath, derived from [buildClasspathClassIndex].
 * Shared by library-metadata filtering and any other package-presence checks.
 */
internal fun buildClasspathPackageIndex(
    files: Collection<File>,
    targetJavaVersion: Int,
): Set<String> =
    buildClasspathClassIndex(files, targetJavaVersion)
        .mapNotNull { className ->
            val lastDot = className.lastIndexOf('.')
            if (lastDot <= 0) null else className.substring(0, lastDot)
        }.toSet()

/**
 * Converts a classpath-relative `.class` path into a binary name, or `null` when the
 * path is not a regular class (e.g. `module-info.class`, or anything under `META-INF/`).
 * Multi-release JAR entries arrive already resolved to their unversioned path (see
 * [versionedClassEntries]); a raw `META-INF/versions/N/...` path is never a class by itself.
 */
internal fun classNameFromClassPath(entryName: String): String? {
    if (!entryName.endsWith(".class")) return null
    if (entryName.endsWith("module-info.class")) return null
    if (entryName.startsWith("META-INF/")) return null
    return entryName.removeSuffix(".class").replace('/', '.')
}

/**
 * Strips Java-style array suffixes (`[]`, possibly repeated) and decodes JVM array
 * descriptors (`[B`, `[Ljava.lang.String;`) down to the element binary name.
 * Returns the normalized name, or `null` when the descriptor is a primitive array
 * (always resolvable — caller should treat as present).
 */
internal fun normalizeTypeForLookup(typeName: String): String? {
    var name = typeName.trim()
    if (name.isEmpty()) return name

    while (name.endsWith("[]")) {
        name = name.removeSuffix("[]").trimEnd()
    }

    if (name.startsWith('[')) {
        var depth = 0
        while (depth < name.length && name[depth] == '[') depth++
        if (depth >= name.length) return name
        return when (name[depth]) {
            in JVM_PRIMITIVE_ARRAY_ELEMENT -> null
            'L' -> {
                val semi = name.indexOf(';', depth)
                if (semi < 0) name.substring(depth + 1) else name.substring(depth + 1, semi)
            }
            else -> name.substring(depth)
        }
    }

    return name
}

/**
 * True when [typeName] can be found as a `.class` on the runtime classpath, or is a
 * JDK/primitive type that lives in the image runtime rather than application JARs.
 */
internal fun isTypeResolvable(
    typeName: String,
    classIndex: Set<String>,
): Boolean {
    val normalized = normalizeTypeForLookup(typeName) ?: return true
    if (normalized.isEmpty()) return true
    if (normalized in JVM_PRIMITIVE_KEYWORDS) return true
    if (JDK_TYPE_PREFIXES.any { normalized.startsWith(it) }) return true
    return normalized in classIndex
}

/**
 * True when [typeName] falls under any of the exact-reachability package prefixes
 * (prefix match, same rule as `--exact-reachability-metadata=`).
 * Empty [packages] means exact mode is off → nothing is protected.
 */
internal fun isUnderExactReachabilityPackages(
    typeName: String,
    packages: Collection<String>,
): Boolean {
    if (packages.isEmpty()) return false
    val normalized = normalizeTypeForLookup(typeName) ?: return false
    return packages.any { prefix ->
        normalized == prefix || normalized.startsWith("$prefix.")
    }
}

/** Type string from a reflection/jni/serialization entry, or null for proxies / missing type. */
internal fun typeNameOfEntry(entry: Map<String, Any?>): String? = entry["type"] as? String

/**
 * Interface names listed on a proxy entry, or empty when [entry] is not a proxy.
 */
@Suppress("UNCHECKED_CAST")
internal fun proxyInterfaceNames(entry: Map<String, Any?>): List<String> {
    val typeValue = entry["type"] as? Map<String, Any?> ?: return emptyList()
    val proxyList = typeValue["proxy"] as? List<*> ?: return emptyList()
    return proxyList.mapNotNull { it as? String }
}

/**
 * Canonical key for proxy entries (`sorted interfaces joined by comma`), or null if not a proxy.
 * Shared by baseline dedup and resolvability.
 */
internal fun proxyKey(entry: Map<String, Any?>): String? {
    val interfaces = proxyInterfaceNames(entry)
    if (interfaces.isEmpty()) return null
    return interfaces.sorted().joinToString(",")
}

/**
 * True when every type referenced by [entry] resolves on [classIndex] (or is JDK).
 * Proxy entries require every interface to resolve. Entries without a type field
 * are treated as resolvable (nothing to check).
 */
internal fun isEntryResolvable(
    entry: Map<String, Any?>,
    classIndex: Set<String>,
): Boolean {
    val proxies = proxyInterfaceNames(entry)
    if (proxies.isNotEmpty()) {
        return proxies.all { isTypeResolvable(it, classIndex) }
    }
    val typeName = typeNameOfEntry(entry) ?: return true
    return isTypeResolvable(typeName, classIndex)
}

/**
 * True when the entry should be protected from unresolvable removal because exact
 * reachability packages cover it. For proxies, any interface under the scope keeps
 * the whole entry.
 */
internal fun isEntryProtectedByExactReachability(
    entry: Map<String, Any?>,
    packages: Collection<String>,
): Boolean {
    if (packages.isEmpty()) return false
    val proxies = proxyInterfaceNames(entry)
    if (proxies.isNotEmpty()) {
        return proxies.any { isUnderExactReachabilityPackages(it, packages) }
    }
    val typeName = typeNameOfEntry(entry) ?: return false
    return isUnderExactReachabilityPackages(typeName, packages)
}

/** Display label for an entry used in task logs. */
internal fun entryDisplayName(entry: Map<String, Any?>): String {
    val proxies = proxyInterfaceNames(entry)
    if (proxies.isNotEmpty()) return "proxy[${proxies.sorted().joinToString(",")}]"
    return typeNameOfEntry(entry) ?: "?"
}
