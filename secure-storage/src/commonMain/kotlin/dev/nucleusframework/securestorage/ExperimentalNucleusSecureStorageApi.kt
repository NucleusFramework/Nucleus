package dev.nucleusframework.securestorage

/**
 * Marks the secure storage API, new in this release: its shape (and the formats behind it) may
 * still change in a minor version. Opt in module-wide with
 * `compilerOptions { optIn.add("dev.nucleusframework.securestorage.ExperimentalNucleusSecureStorageApi") }`
 * or per use site with `@OptIn(ExperimentalNucleusSecureStorageApi::class)`.
 */
@RequiresOptIn(
    message = "The secure storage API is experimental: it may change in a minor release.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.TYPEALIAS,
)
@MustBeDocumented
public annotation class ExperimentalNucleusSecureStorageApi
