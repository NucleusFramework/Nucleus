# Generated JNI headers

Kotlin has no `javac -h`, so every `Java_…` export used to be spelled by hand, with nothing
tying it to its `external fun`. A renamed Kotlin method left a dead export behind and an
`UnsatisfiedLinkError` at run time. A parameter added on one side only compiled fine. That is
how `autolaunch` shipped a Windows `nativeIsStartupActivation` export that no Kotlin code
declared, from the module's first commit.

`nucleus.native-module` now generates the prototypes and checks the exports against them.

## What the convention plugin registers

Every module that applies `nucleus.native-module` gets two tasks. There is nothing to declare.

- **`generateJniHeaders`** reads the module's compiled classes with ASM: the `main` source set,
  or `compileKotlinJvm` in a multiplatform module. It writes
  `src/main/native/jni/nucleus_<module>_jni.h`, with one `JNIEXPORT` prototype per native
  method, in `javac -h`'s types: `jclass` for a static method, `jobject` for an instance one,
  `jstring`, `j<prim>Array`, `jobjectArray`. Long names (`__<args>`) are used only for
  overloaded natives, as the JVM expects. GraalVM `@CFunction` / `@InvokeCFunctionPointer`
  natives are skipped, since they are C calls and not JNI exports. A module without C-family
  sources (a Rust-only one) gets no header. Like `apiDump`, it rewrites a committed file, so
  nothing depends on it: run it by hand.
- **`checkJniHeaders`** is wired into `check` / `preMerge`. It fails when:
  - the committed header differs from what `generateJniHeaders` would write;
  - a native source defines a `Java_…` function that no `external fun` declares;
  - an `external fun` has no definition in any native source of the module.

The header is committed, like the API dumps, because CI's natives jobs run the `build.sh` /
`build.bat` scripts directly, without Gradle.

## Using the header

Each C / Objective-C / C++ source that defines exports includes it right after `<jni.h>`:

```c
#include <jni.h>
#include "../jni/nucleus_darkmode_detector_jni.h"
```

The definition must then match the prototype. A different arity or primitive type is a
compile error on every compiler. In C, `jobject`, `jclass`, `jstring` and the array types are
all one typedef, so a mix-up between them only fails in C++ and Objective-C++. The header puts
its prototypes in an `extern "C"` block of its own.

After changing an `external fun`, run `./gradlew :<module>:generateJniHeaders`, fix the native
side until it compiles, and commit the header.

## How exports are found

The symbol check is a textual scan, not a preprocessor. It recognizes:

- `Java_…(` spelled out (C), and `fn Java_…(` / `fn Java_…<'local>(` (Rust);
- function-like macros that paste a parameter onto a `Java_…` prefix,
  `#define BRIDGE(name) Java_dev_…_Bridge_##name`, used as `BRIDGE(nativeFoo)`;
- macros that hand a parameter on to such a macro
  (`#define ACCESSORS(get, set) MEMORY(get) … MEMORY(set)`).

A file's own macros win over those of the module's headers, so each per-OS bridge can define
its own `BRIDGE`. An export built any other way, such as a prefix macro pasted through a
`CONCAT(a, b)` indirection, is invisible to the scan and reported as missing. Spell it with one
of the forms above (scheduler's two bridges were rewritten that way).

Comments are ignored, so a `Java_…` named in a comment is not taken for a definition.

## Callback helpers

The header also carries two helpers for every Kotlin method marked
`@NativeImageAccess(jni = true)`, the methods native code calls. They replace the
`FindClass` / `GetMethodID` / `Call…Method` sequence and its hand-written signature string.

```c
/* On a thread the JVM already knows (inside a native method, or after your own attach). */
jint options = nucleus_call_NativeMacNotificationBridge_onWillPresentNotification(env, jId, …);

/* From any thread: attaches it as a daemon if needed, reports and clears any exception, detaches. */
nucleus_cb_NativeDarkModeBridge_onThemeChanged(g_jvm, isDark);
```

- **`nucleus_call_<Class>_<method>(env, …)`** resolves the class and method once, into a cache of
  its own. A global reference holds the class, and the cache is filled with an atomic
  compare-and-swap, so concurrent first calls are safe. Then it calls. An exception is left
  pending for the caller. A failed lookup is reported the same way: the result is 0 / `NULL`
  and the `NoClassDefFoundError` / `NoSuchMethodError` is pending. A caller that checks for an
  exception after the call keeps its fallback.
- **`nucleus_cb_<Class>_<method>(vm, …)`** is the full callback from a native thread. It is the
  pattern the bridges wrote by hand: `GetEnv`, `AttachCurrentThreadAsDaemon` when the thread is
  detached, the call, `nucleus_jni_clear_exception`, and `DetachCurrentThread` only if it
  attached the thread. It is generated only for `void` and primitive results, because a local
  reference returned after a detach would already be dead.
- An instance method takes the receiver first (`jobject receiver`). On another thread it must
  be a global reference.
- The helpers are named after the class's simple name. The mangled full name is used when two
  classes of the module share a simple name, and a `__<args>` suffix is added for overloads.
  Parameter names come from the Kotlin declaration.
- The shared logic lives once in `native-common/nucleus_jni.h`: `nucleus_jni_resolve_method`,
  `nucleus_jni_enter` / `nucleus_jni_leave`, and `NUCLEUS_JNI_ENV_FN`, which lets the same
  helper compile as C and as C++.

The helpers are typed, so a wrong argument count or primitive type is a compile error. During
the migration of `notification-macos`, three calls handed to the wrong callback did not compile.

Migrated so far: `darkmode-detector` (macOS, Linux, Windows) and `notification-macos`. Other
modules still resolve their callbacks by hand. Their headers already carry the helpers, which
are `static inline` and cost nothing until called.
