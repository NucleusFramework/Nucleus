package dev.nucleusframework.pdf

/**
 * Marks the `pdf` API that only `pdf-compose` may use (zero-copy rendering into its bitmaps):
 * it can change in any release.
 */
@RequiresOptIn(
    message = "Internal to the Nucleus PDF modules: it can change in any release.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
public annotation class InternalNucleusPdfApi
