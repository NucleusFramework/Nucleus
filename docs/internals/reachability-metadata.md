# Generated reachability metadata

Every runtime module that native code calls into ships a
`META-INF/native-image/dev.nucleusframework/nucleus.<module>/reachability-metadata.json`. Without
it, native-image's closed-world analysis removes the classes and members only JNI reaches, and
the bridge fails at run time with nothing reported at build time.

The file is generated from annotations, not written by hand.

## Annotating

`graalvm-annotations` holds `@NativeImageAccess` (`BINARY` retention: in the class files, never
loaded at run time, so modules take it `compileOnly`).

```kotlin
internal object NativeFooBridge {
    @JvmStatic
    @NativeImageAccess(jni = true)
    fun onNativeEvent(handle: Long, path: String?) { … }
}

// A type the native side only looks up (FindClass, RegisterNatives).
@NativeImageAccess(jni = true)
internal object NativeBarBridge { … }

// allDeclaredConstructors / allDeclaredMethods / allDeclaredFields.
@NativeImageAccess(jni = true, members = [Member.METHODS, Member.FIELDS])
internal object NativeBazBridge { … }

// A class built from native code: register its constructors from the class. An annotation on
// the primary constructor works too, but ktlint then re-indents the whole class body.
@NativeImageAccess(jni = true, members = [Member.CONSTRUCTORS])
public data class Frame(
    @NativeImageAccess(jni = true) val handle: Long, // a field the native side reads
)
```

- `jni = true` adds `jniAccessible`; without it the entry is reflection-only.
- On a class, the type alone is registered, plus the member kinds listed in `members`.
- On a member, that member alone, with the parameter types read from the bytecode: `@JvmStatic`
  bridges, `internal` name mangling, arrays (`int[]`, never the descriptor `[I`) and value
  classes come out exactly as the JVM sees them.
- Kotlin copies the annotation onto an interface's `$DefaultImpls` bridges; the generator skips
  those classes.

## Build wiring

`nucleusNative { reachabilityMetadata() }` (`buildSrc`, `ReachabilityMetadata.kt`) registers
`generateReachabilityMetadata`. It scans the main classes (the `jvm` target's in a multiplatform
module), merges the result into `src/main/native-image/reachability-metadata.json` when that file
exists, and adds the output to the module's resources. A hand-written file still under
`src/main/resources` or `src/jvmMain/resources` fails the build: two files at one JAR path would
collide.

`src/main/native-image/` keeps what an annotation cannot express: JDK and third-party types
(`java.lang.Runnable`, AWT, androidx), `resources` / `serialization` sections, the `INSTANCE`
field of a Kotlin `object`, and declarations in `commonMain` (the annotation is JVM-only). Not
`src/main/graalvm/`: `.gitignore` drops `**/graalvm/reachability-metadata.json`, the tracing
agent's output in the apps. A type
present in both gets the union of the two registrations.

## Migration (Dec 2026)

The 36 hand-written files of the modules applying `nucleus.native-module` (core-runtime now
applies it for the generation alone) were moved onto annotations and each generated file compared
semantically with the old one. All matched except where the old file was wrong:

- `scheduler` (macOS) wrote array parameters as JVM descriptors (`[I`, `[Ljava.lang.String;`)
  where the metadata format expects `int[]` / `java.lang.String[]`, so those three natives were
  most likely never registered.
- `scheduler` (Windows) registered `nativeCreatePeriodicTask` with 5 parameters; it has 6.

Still hand-written: `window-jewel` (a single JDK type, no `nucleus.native-module`) and `pdfium`,
whose JNI bridge is generated code in its own `jniMain` / `directMain` source sets.
