#ifndef NUCLEUS_JNI_H
#define NUCLEUS_JNI_H

#include <jni.h>

/*
 * Shared JNI helpers for every Nucleus native bridge.
 *
 * Pending exceptions must never be ExceptionClear'd silently: a Kotlin
 * listener that throws would otherwise vanish with no log line. Call
 * nucleus_jni_clear_exception() instead; it reports through
 * JniExceptionReporter (JUL) and falls back to ExceptionDescribe.
 */

#ifdef __cplusplus
#define NUCLEUS_JNI_EXCEPTION_CHECK(env) ((env)->ExceptionCheck())
#define NUCLEUS_JNI_EXCEPTION_OCCURRED(env) ((env)->ExceptionOccurred())
#define NUCLEUS_JNI_EXCEPTION_CLEAR(env) ((env)->ExceptionClear())
#define NUCLEUS_JNI_EXCEPTION_DESCRIBE(env) ((env)->ExceptionDescribe())
#define NUCLEUS_JNI_EXCEPTION_THROW(env, thrown) ((env)->Throw(thrown))
#define NUCLEUS_JNI_FIND_CLASS(env, name) ((env)->FindClass(name))
#define NUCLEUS_JNI_GET_STATIC_METHOD_ID(env, cls, name, sig) \
    ((env)->GetStaticMethodID(cls, name, sig))
#define NUCLEUS_JNI_CALL_STATIC_VOID_METHOD(env, cls, mid, arg) \
    ((env)->CallStaticVoidMethod(cls, mid, arg))
#define NUCLEUS_JNI_DELETE_LOCAL_REF(env, ref) ((env)->DeleteLocalRef(ref))
#else
#define NUCLEUS_JNI_EXCEPTION_CHECK(env) ((*(env))->ExceptionCheck(env))
#define NUCLEUS_JNI_EXCEPTION_OCCURRED(env) ((*(env))->ExceptionOccurred(env))
#define NUCLEUS_JNI_EXCEPTION_CLEAR(env) ((*(env))->ExceptionClear(env))
#define NUCLEUS_JNI_EXCEPTION_DESCRIBE(env) ((*(env))->ExceptionDescribe(env))
#define NUCLEUS_JNI_EXCEPTION_THROW(env, thrown) ((*(env))->Throw(env, thrown))
#define NUCLEUS_JNI_FIND_CLASS(env, name) ((*(env))->FindClass(env, name))
#define NUCLEUS_JNI_GET_STATIC_METHOD_ID(env, cls, name, sig) \
    ((*(env))->GetStaticMethodID(env, cls, name, sig))
#define NUCLEUS_JNI_CALL_STATIC_VOID_METHOD(env, cls, mid, arg) \
    ((*(env))->CallStaticVoidMethod(env, cls, mid, arg))
#define NUCLEUS_JNI_DELETE_LOCAL_REF(env, ref) ((*(env))->DeleteLocalRef(env, ref))
#endif

#define NUCLEUS_JNI_REPORTER_CLASS "dev/nucleusframework/core/runtime/JniExceptionReporter"
#define NUCLEUS_JNI_REPORTER_METHOD "report"
#define NUCLEUS_JNI_REPORTER_SIGNATURE "(Ljava/lang/Throwable;)V"

/**
 * If a JNI exception is pending, report it and clear it so native code can
 * continue. Returns JNI_TRUE when an exception was present.
 */
static inline jboolean nucleus_jni_clear_exception(JNIEnv *env) {
    if (env == NULL || !NUCLEUS_JNI_EXCEPTION_CHECK(env)) {
        return JNI_FALSE;
    }

    jthrowable thrown = NUCLEUS_JNI_EXCEPTION_OCCURRED(env);
    NUCLEUS_JNI_EXCEPTION_CLEAR(env);

    jclass reporter = NUCLEUS_JNI_FIND_CLASS(env, NUCLEUS_JNI_REPORTER_CLASS);
    if (reporter == NULL) {
        NUCLEUS_JNI_EXCEPTION_CLEAR(env);
        if (thrown != NULL) {
            NUCLEUS_JNI_EXCEPTION_THROW(env, thrown);
            NUCLEUS_JNI_EXCEPTION_DESCRIBE(env);
            NUCLEUS_JNI_EXCEPTION_CLEAR(env);
            NUCLEUS_JNI_DELETE_LOCAL_REF(env, thrown);
        }
        return JNI_TRUE;
    }

    jmethodID report = NUCLEUS_JNI_GET_STATIC_METHOD_ID(
        env,
        reporter,
        NUCLEUS_JNI_REPORTER_METHOD,
        NUCLEUS_JNI_REPORTER_SIGNATURE
    );
    if (report == NULL) {
        NUCLEUS_JNI_EXCEPTION_CLEAR(env);
        NUCLEUS_JNI_DELETE_LOCAL_REF(env, reporter);
        if (thrown != NULL) {
            NUCLEUS_JNI_EXCEPTION_THROW(env, thrown);
            NUCLEUS_JNI_EXCEPTION_DESCRIBE(env);
            NUCLEUS_JNI_EXCEPTION_CLEAR(env);
            NUCLEUS_JNI_DELETE_LOCAL_REF(env, thrown);
        }
        return JNI_TRUE;
    }

    NUCLEUS_JNI_CALL_STATIC_VOID_METHOD(env, reporter, report, thrown);
    if (NUCLEUS_JNI_EXCEPTION_CHECK(env)) {
        NUCLEUS_JNI_EXCEPTION_CLEAR(env);
        if (thrown != NULL) {
            NUCLEUS_JNI_EXCEPTION_THROW(env, thrown);
            NUCLEUS_JNI_EXCEPTION_DESCRIBE(env);
            NUCLEUS_JNI_EXCEPTION_CLEAR(env);
        }
    }

    NUCLEUS_JNI_DELETE_LOCAL_REF(env, reporter);
    if (thrown != NULL) {
        NUCLEUS_JNI_DELETE_LOCAL_REF(env, thrown);
    }
    return JNI_TRUE;
}

/*
 * Support for the callback helpers generated into each module's JNI header
 * (generateJniHeaders: nucleus_call_* / nucleus_cb_*).
 */

/* C reaches the function tables through a pointer, C++ through a member. */
#ifdef __cplusplus
#define NUCLEUS_JNI_ENV_FN(env) ((env)->functions)
#define NUCLEUS_JNI_VM_FN(vm) ((vm)->functions)
#else
#define NUCLEUS_JNI_ENV_FN(env) (*(env))
#define NUCLEUS_JNI_VM_FN(vm) (*(vm))
#endif

#if defined(_MSC_VER)
#include <intrin.h>
#endif

/* Acquire load of a pointer published by nucleus_jni_publish_ptr. */
static inline void *nucleus_jni_load_ptr(void *volatile *target) {
#if defined(_MSC_VER)
    return _InterlockedCompareExchangePointer(target, NULL, NULL);
#else
    return __atomic_load_n(target, __ATOMIC_ACQUIRE);
#endif
}

/* Stores value into a still-NULL target; JNI_FALSE when another thread got there first. */
static inline jboolean nucleus_jni_publish_ptr(void *volatile *target, void *value) {
#if defined(_MSC_VER)
    return _InterlockedCompareExchangePointer(target, value, NULL) == NULL ? JNI_TRUE : JNI_FALSE;
#else
    void *expected = NULL;
    return __atomic_compare_exchange_n(target, &expected, value, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)
               ? JNI_TRUE
               : JNI_FALSE;
#endif
}

/*
 * Resolves a class and one of its methods once, into the caller's static
 * cache (*cls holds a global reference, kept for the life of the process).
 * Returns JNI_FALSE when either is missing, with the NoClassDefFoundError /
 * NoSuchMethodError left pending exactly like an exception the call threw.
 */
static inline jboolean nucleus_jni_resolve_method(
    JNIEnv *env,
    jclass *cls,
    jmethodID *mid,
    const char *className,
    const char *name,
    const char *signature,
    jboolean isStatic
) {
    if (nucleus_jni_load_ptr((void *volatile *)mid) != NULL) {
        return JNI_TRUE;
    }
    jclass global = (jclass)nucleus_jni_load_ptr((void *volatile *)cls);
    if (global == NULL) {
        jclass local = NUCLEUS_JNI_ENV_FN(env)->FindClass(env, className);
        if (local == NULL) {
            return JNI_FALSE;
        }
        global = (jclass)NUCLEUS_JNI_ENV_FN(env)->NewGlobalRef(env, local);
        NUCLEUS_JNI_ENV_FN(env)->DeleteLocalRef(env, local);
        if (global == NULL) {
            return JNI_FALSE;
        }
        if (!nucleus_jni_publish_ptr((void *volatile *)cls, (void *)global)) {
            NUCLEUS_JNI_ENV_FN(env)->DeleteGlobalRef(env, global);
            global = (jclass)nucleus_jni_load_ptr((void *volatile *)cls);
        }
    }
    jmethodID id = isStatic ? NUCLEUS_JNI_ENV_FN(env)->GetStaticMethodID(env, global, name, signature)
                            : NUCLEUS_JNI_ENV_FN(env)->GetMethodID(env, global, name, signature);
    if (id == NULL) {
        return JNI_FALSE;
    }
    /* A thread that lost the race resolved the very same ID. */
    nucleus_jni_publish_ptr((void *volatile *)mid, (void *)id);
    return JNI_TRUE;
}

/*
 * The calling thread's JNIEnv, attaching the thread as a daemon when the JVM
 * does not know it yet (*attached is then JNI_TRUE, for nucleus_jni_leave).
 * NULL when vm is NULL or the attach fails.
 */
static inline JNIEnv *nucleus_jni_enter(JavaVM *vm, jboolean *attached) {
    JNIEnv *env = NULL;
    *attached = JNI_FALSE;
    if (vm == NULL) {
        return NULL;
    }
    jint status = NUCLEUS_JNI_VM_FN(vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if (NUCLEUS_JNI_VM_FN(vm)->AttachCurrentThreadAsDaemon(vm, (void **)&env, NULL) != JNI_OK) {
            return NULL;
        }
        *attached = JNI_TRUE;
    } else if (status != JNI_OK) {
        return NULL;
    }
    return env;
}

/* Detaches the thread when nucleus_jni_enter attached it. */
static inline void nucleus_jni_leave(JavaVM *vm, jboolean attached) {
    if (attached) {
        NUCLEUS_JNI_VM_FN(vm)->DetachCurrentThread(vm);
    }
}

#endif /* NUCLEUS_JNI_H */
