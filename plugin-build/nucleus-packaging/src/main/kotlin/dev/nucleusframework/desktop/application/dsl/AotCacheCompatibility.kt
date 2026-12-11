package dev.nucleusframework.desktop.application.dsl

/**
 * Portability profile of the generated JDK 25+ AOT cache.
 */
public enum class AotCacheCompatibility(
    /** True when CPU-specific adapter code caching must be disabled for portability. */
    public val disableAdapterCaching: Boolean,
) {
    /** Stores class metadata only — safe for redistribution across any CPU of the target arch. */
    COMPATIBILITY(disableAdapterCaching = true),

    /** Keeps the JDK default behaviour, including cached adapter code (build-machine CPU only). */
    NATIVE(disableAdapterCaching = false),
}
