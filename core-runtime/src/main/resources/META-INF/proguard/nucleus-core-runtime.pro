# Every Nucleus module with native code depends on core-runtime, so the rules that
# protect JNI for all of them live here.

# Native entry points are resolved by symbol name (Java_<pkg>_<class>_<method>), so
# renaming a class or a method that declares `native` is an UnsatisfiedLinkError at the
# first call, never a build failure. Unused classes can still be shrunk away.
-keepclasseswithmembernames,includedescriptorclasses class dev.nucleusframework.** {
    native <methods>;
}

# Bridge objects are also looked up from native code (FindClass + GetStaticMethodID)
# for callbacks such as onHotKey or onToastActivated. Those are ordinary JVM methods
# with no caller ProGuard can see, so the bridges are kept whole. They are thin JNI shims.
-keep class dev.nucleusframework.**Bridge { *; }
-keep class dev.nucleusframework.**Jni { *; }

# Native code reports a cleared pending exception through this method, resolved by name
# (nucleus_jni_clear_exception in native-common, or its Rust counterpart). No JVM code
# calls it, so without this rule it is stripped and the helper falls back to
# ExceptionDescribe on stderr, bypassing java.util.logging.
-keep class dev.nucleusframework.core.runtime.JniExceptionReporter {
    public static void report(java.lang.Throwable);
}
