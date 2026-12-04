package dev.nucleusframework.packaging

/**
 * Marks internal `nucleus-packaging` helpers shared with Nucleus build-tool adapters (`:plugin`
 * and `:cli`). Not part of the supported public API: declarations marked with this annotation are
 * excluded from binary-compatibility tracking and may change or be removed in any release.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message =
        "This is an internal Nucleus packaging API shared with Nucleus build-tool adapters " +
            "(:plugin and :cli). Do not rely on it from external code.",
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.TYPEALIAS,
)
public annotation class InternalNucleusPackagingApi
