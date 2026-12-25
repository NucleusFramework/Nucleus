/**
 * Regression test for the context flush control in nucleus_tao_egl.c: which
 * attributes the window's GL context is created with, what happens when the
 * driver refuses them, and that a glFlush precedes the switches away from it.
 *
 * Includes the source and replaces the EGL entry points with fakes, so it
 * needs no GPU, display or JVM.
 *
 * Build & run from window-runtime (Linux, JAVA_HOME = a JDK):
 *   cc -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -I src/main/native/linux \
 *      src/test/native/linux/nucleus_tao_egl_flush_test.c -ldl -o /tmp/egl_flush_test \
 *   && /tmp/egl_flush_test
 */

#include "nucleus_tao_egl.c"

#define MAX_CALLS 8
#define COMPAT EGL_CONTEXT_OPENGL_COMPATIBILITY_PROFILE_BIT
#define CORE   EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT

static const char WITH_EXT[]    = "EGL_KHR_context_flush_control EGL_KHR_fence_sync";
static const char WITHOUT_EXT[] = "EGL_KHR_context_flush_control_other EGL_KHR_fence_sync";

static int failures = 0;

static void check(int ok, const char *what) {
    if (ok) {
        printf("ok: %s\n", what);
    } else {
        fprintf(stderr, "FAIL: %s\n", what);
        failures++;
    }
}

/* ── Fake driver ────────────────────────────────────────────────────────── */

static const char *fake_exts;
static int refuse_flush_control;
static int refuse_compat;
static int refuse_all;
static int has_glflush;

static int  creates;
static int  created_profile[MAX_CALLS];
static int  created_none[MAX_CALLS];
static int  malformed;

static EGLContext current;
static char       calls[MAX_CALLS + 1]; /* 'F' = glFlush, 'M' = eglMakeCurrent */

static void note(char c) {
    size_t n = strlen(calls);
    if (n < MAX_CALLS) calls[n] = c;
}

static const char *fake_query_string(EGLDisplay d, EGLint name) {
    (void) d;
    return name == NUCLEUS_EGL_EXTENSIONS ? fake_exts : "1.5";
}

static EGLContext fake_create_context(EGLDisplay d, EGLConfig c, EGLContext share, const EGLint *attrs) {
    (void) d; (void) c; (void) share;
    int profile = 0, none = 0, pairs = 0;
    for (; attrs[0] != EGL_NONE; attrs += 2, ++pairs) {
        switch (attrs[0]) {
            case EGL_CONTEXT_MAJOR_VERSION:
            case EGL_CONTEXT_MINOR_VERSION:
                if (attrs[1] != 3) malformed = 1;
                break;
            case EGL_CONTEXT_OPENGL_PROFILE_MASK:
                profile = attrs[1];
                break;
            case EGL_CONTEXT_RELEASE_BEHAVIOR_KHR:
                none = attrs[1] == EGL_CONTEXT_RELEASE_BEHAVIOR_NONE_KHR;
                break;
            default:
                malformed = 1;
                return EGL_NO_CONTEXT;
        }
    }
    if (pairs != 3 + none) malformed = 1;
    if (creates < MAX_CALLS) {
        created_profile[creates] = profile;
        created_none[creates]    = none;
    }
    creates++;
    if (refuse_all || (none && refuse_flush_control) || (profile == COMPAT && refuse_compat)) {
        return EGL_NO_CONTEXT;
    }
    return (EGLContext) 0x1;
}

static EGLBoolean fake_make_current(EGLDisplay d, EGLSurface draw, EGLSurface read, EGLContext ctx) {
    (void) d; (void) draw; (void) read;
    note('M');
    current = ctx;
    return EGL_TRUE;
}

static EGLContext fake_get_current_context(void) { return current; }
static void fake_glflush(void) { note('F'); }

static void *fake_get_proc_address(const char *name) {
    return has_glflush && strcmp(name, "glFlush") == 0 ? (void *) fake_glflush : NULL;
}

/** A driver with everything working, before the test breaks something. */
static void reset(const char *kill_switch) {
    fake_exts = WITH_EXT;
    refuse_flush_control = refuse_compat = refuse_all = 0;
    has_glflush = 1;
    creates = 0;
    malformed = 0;
    current = EGL_NO_CONTEXT;
    memset(calls, 0, sizeof(calls));
    p_eglQueryString       = fake_query_string;
    p_eglCreateContext     = fake_create_context;
    p_eglMakeCurrent       = fake_make_current;
    p_eglGetCurrentContext = fake_get_current_context;
    p_eglGetProcAddress    = fake_get_proc_address;
    if (kill_switch) setenv("NUCLEUS_TAO_FLUSH_CONTROL", kill_switch, 1);
    else unsetenv("NUCLEUS_TAO_FLUSH_CONTROL");
}

/** Runs create_gl_context and compares its attempts with [want], e.g. "C+ C-". */
static void expect_attempts(const char *want, int want_ctx, const char *what) {
    resolve_flush_control();
    const int got_ctx = create_gl_context(NULL, NULL) != EGL_NO_CONTEXT;
    char got[3 * MAX_CALLS + 1] = "";
    for (int i = 0; i < creates && i < MAX_CALLS; ++i) {
        size_t n = strlen(got);
        snprintf(got + n, sizeof(got) - n, "%s%c%c", i ? " " : "",
                 created_profile[i] == COMPAT ? 'C' : created_profile[i] == CORE ? 'O' : '?',
                 created_none[i] ? '+' : '-');
    }
    const int ok = !malformed && got_ctx == want_ctx && strcmp(got, want) == 0;
    if (!ok) fprintf(stderr, "attempts \"%s\", want \"%s\"; malformed=%d\n", got, want, malformed);
    check(ok, what);
}

/** Render thread binds, then releases for the swap thread. */
static void expect_handoff(const char *want, const char *what) {
    resolve_flush_control();
    EglAttachment att;
    memset(&att, 0, sizeof(att));
    att.context = (EGLContext) 0x1;
    const jlong handle = (jlong) (uintptr_t) &att;
    Java_dev_nucleusframework_window_tao_ffi_NativeTaoEglBridge_nativeMakeCurrent(NULL, NULL, handle);
    Java_dev_nucleusframework_window_tao_ffi_NativeTaoEglBridge_nativeReleaseCurrent(NULL, NULL, handle);
    if (strcmp(calls, want) != 0) fprintf(stderr, "calls \"%s\", want \"%s\"\n", calls, want);
    check(strcmp(calls, want) == 0, what);
}

static EGLBoolean fake_destroy_context(EGLDisplay d, EGLContext c) {
    (void) d; (void) c;
    return EGL_TRUE;
}

/** Tears a window down while its context is current. */
static void expect_detach(const char *want, const char *what) {
    resolve_flush_control();
    p_eglDestroyContext = fake_destroy_context;
    EglAttachment *att = (EglAttachment *) calloc(1, sizeof(*att));
    att->display = (EGLDisplay) 0x1;
    att->context = (EGLContext) 0x1;
    current = att->context;
    Java_dev_nucleusframework_window_tao_ffi_NativeTaoEglBridge_nativeDetach(NULL, NULL, (jlong) (uintptr_t) att);
    if (strcmp(calls, want) != 0) fprintf(stderr, "calls \"%s\", want \"%s\"\n", calls, want);
    check(strcmp(calls, want) == 0, what);
}

int main(void) {
    /* C = compatibility profile, O = core; + = release behavior NONE. */
    reset(NULL);
    expect_attempts("C+", 1, "extension present: no flush on release");

    reset(NULL);
    fake_exts = WITHOUT_EXT;
    expect_attempts("C-", 1, "extension absent: default context, even on EGL 1.5");

    reset(NULL);
    fake_exts = NULL;
    expect_attempts("C-", 1, "no extension string: default context");

    reset(NULL);
    refuse_flush_control = 1;
    expect_attempts("C+ C-", 1, "attribute refused: same profile without it");

    reset(NULL);
    refuse_flush_control = refuse_compat = 1;
    expect_attempts("C+ C- O+ O-", 1, "attribute and compat refused: default core context");

    reset(NULL);
    refuse_all = 1;
    expect_attempts("C+ C- O+ O-", 0, "everything refused: no context");

    reset(NULL);
    has_glflush = 0;
    expect_attempts("C-", 1, "no glFlush: EGL keeps flushing on release");

    reset("0");
    expect_attempts("C-", 1, "NUCLEUS_TAO_FLUSH_CONTROL=0: default context");

    reset("1");
    expect_attempts("C+", 1, "NUCLEUS_TAO_FLUSH_CONTROL=1: on");

    /* F = glFlush, M = eglMakeCurrent. Nothing is current at the first bind. */
    reset(NULL);
    expect_handoff("MFM", "glFlush before the context is released");

    reset(NULL);
    current = (EGLContext) 0x2;
    expect_handoff("FMFM", "glFlush before another current context is replaced");

    reset("0");
    current = (EGLContext) 0x2;
    expect_handoff("MM", "NUCLEUS_TAO_FLUSH_CONTROL=0: no glFlush");

    reset(NULL);
    has_glflush = 0;
    expect_handoff("MM", "no glFlush: plain eglMakeCurrent");

    reset(NULL);
    expect_detach("FM", "glFlush before a window's context is torn down");

    /* Last, as it replaces the fakes with the system's libraries. */
    reset(NULL);
    p_glFlush = NULL;
    if (load_libs()) check(p_glFlush != NULL, "load_libs resolves glFlush");
    else printf("skipped: load_libs resolves glFlush (no EGL or X11 library here)\n");

    if (failures) {
        fprintf(stderr, "%d test(s) failed\n", failures);
        return 1;
    }
    printf("all flush control tests passed\n");
    return 0;
}
