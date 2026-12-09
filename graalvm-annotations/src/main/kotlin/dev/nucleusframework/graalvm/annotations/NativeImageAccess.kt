package dev.nucleusframework.graalvm.annotations

/**
 * Registers the annotated declaration in the GraalVM native-image reachability metadata that the
 * Nucleus build generates from the compiled classes (`reachability-metadata.json`), so it
 * survives native-image's closed-world analysis.
 *
 * - On a **class**: the type itself (what `Class.forName` or JNI `FindClass` needs), plus every
 *   declared member of the kinds listed in [members].
 * - On a **constructor, function, property accessor or field**: that member alone, with the
 *   exact JVM parameter types read from the bytecode (`@JvmStatic`, `internal` name mangling and
 *   value classes included).
 *
 * The annotation is kept in the class files only (`BINARY`): it costs nothing at run time and
 * needs no reflection, so a `compileOnly` dependency on it is enough.
 *
 * ```kotlin
 * internal object NativeBridge {
 *     // Called back from the native library.
 *     @JvmStatic
 *     @NativeImageAccess(jni = true)
 *     fun onNativeEvent(handle: Long, path: String?) { … }
 * }
 * ```
 *
 * @property jni also make the declaration reachable from native code through JNI
 *   (`FindClass`, `GetMethodID`, `GetFieldID`, `RegisterNatives`), on top of reflection
 * @property members on a class, the kinds of declared members registered with it; ignored on a
 *   member
 */
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY_GETTER,
    AnnotationTarget.PROPERTY_SETTER,
    AnnotationTarget.FIELD,
)
@Retention(AnnotationRetention.BINARY)
@MustBeDocumented
public annotation class NativeImageAccess(
    val jni: Boolean = false,
    val members: Array<Member> = [],
) {
    /** A kind of declared member a class-level [NativeImageAccess] registers. */
    public enum class Member {
        /** Every declared constructor (`allDeclaredConstructors`). */
        CONSTRUCTORS,

        /** Every declared method (`allDeclaredMethods`). */
        METHODS,

        /** Every declared field (`allDeclaredFields`). */
        FIELDS,
    }
}
