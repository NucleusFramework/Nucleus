package dev.nucleusframework.desktop.application.internal.analyzer

import dev.nucleusframework.desktop.application.internal.CoreJson

/**
 * Builds a `reachability-metadata.json` string in the GraalVM format from static analysis results.
 */
internal fun buildReachabilityMetadataJson(
    reflectionEntries: Set<ReflectionEntry>,
    jniEntries: Set<JniEntry>,
    resourcePatterns: Set<ResourcePattern>,
): String {
    val root = linkedMapOf<String, Any>()

    if (reflectionEntries.isNotEmpty()) {
        root["reflection"] =
            reflectionEntries
                .sortedBy { it.type }
                .map { it.toJsonMap() }
    }

    if (jniEntries.isNotEmpty()) {
        root["jni"] =
            jniEntries
                .sortedBy { it.type }
                .map { it.toJsonMap() }
    }

    if (resourcePatterns.isNotEmpty()) {
        root["resources"] =
            resourcePatterns
                .sortedBy { (it.glob ?: it.bundle).orEmpty() }
                .map { it.toJsonMap() }
    }

    return CoreJson.toPrettyJson(root) + "\n"
}

private fun ReflectionEntry.toJsonMap(): Map<String, Any?> {
    val map = linkedMapOf<String, Any?>("type" to type)
    if (allDeclaredFields) map["allDeclaredFields"] = true
    if (allDeclaredMethods) map["allDeclaredMethods"] = true
    if (allDeclaredConstructors) map["allDeclaredConstructors"] = true
    if (allPublicFields) map["allPublicFields"] = true
    if (allPublicMethods) map["allPublicMethods"] = true
    if (allPublicConstructors) map["allPublicConstructors"] = true
    if (unsafeAllocated) map["unsafeAllocated"] = true
    if (methods.isNotEmpty()) {
        map["methods"] = methods.sortedBy { it.name }.map { it.toJsonMap() }
    }
    if (fields.isNotEmpty()) {
        map["fields"] = fields.sorted().map { mapOf("name" to it) }
    }
    return map
}

private fun JniEntry.toJsonMap(): Map<String, Any?> {
    val map = linkedMapOf<String, Any?>("type" to type)
    if (jniAccessible) map["jniAccessible"] = true
    if (methods.isNotEmpty()) {
        map["methods"] = methods.sortedBy { it.name }.map { it.toJsonMap() }
    }
    if (fields.isNotEmpty()) {
        map["fields"] = fields.sorted().map { mapOf("name" to it) }
    }
    return map
}

private fun MethodSignature.toJsonMap(): Map<String, Any?> {
    val map = linkedMapOf<String, Any?>("name" to name)
    if (parameterTypes.isNotEmpty()) {
        map["parameterTypes"] = parameterTypes
    }
    return map
}

private fun ResourcePattern.toJsonMap(): Map<String, Any?> {
    val map = linkedMapOf<String, Any?>()
    if (glob != null) map["glob"] = glob
    if (bundle != null) map["bundle"] = bundle
    if (module != null) map["module"] = module
    return map
}
