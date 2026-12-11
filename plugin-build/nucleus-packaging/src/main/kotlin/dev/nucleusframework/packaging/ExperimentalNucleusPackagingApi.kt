package dev.nucleusframework.packaging

/**
 * Marks declarations belonging to the experimental Nucleus Packaging API.
 *
 * The public API surface of `nucleus-packaging` may change or be removed without a deprecation
 * cycle until v1.0 is stabilized. Opt in explicitly with
 * `@OptIn(ExperimentalNucleusPackagingApi::class)` or module-wide via
 * `-opt-in=dev.nucleusframework.packaging.ExperimentalNucleusPackagingApi`.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message =
        "This Nucleus Packaging API is experimental and may change before 1.0. " +
            "Opt in with @OptIn(dev.nucleusframework.packaging.ExperimentalNucleusPackagingApi::class).",
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.TYPEALIAS,
)
public annotation class ExperimentalNucleusPackagingApi
