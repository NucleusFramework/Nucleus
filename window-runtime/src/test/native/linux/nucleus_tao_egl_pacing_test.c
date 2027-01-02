/**
 * Regression test for the Wayland frame-callback pacing in nucleus_tao_egl.c
 * (#1126): while the compositor withholds the callback of a hidden window,
 * presents keep the one pending callback and request no new one, and pacing
 * goes back to one callback per frame once it is answered.
 *
 * Includes the source and replaces the libwayland and EGL entry points with
 * fakes, so it needs no compositor, GPU, display or JVM.
 *
 * Build & run from window-runtime (Linux, JAVA_HOME = a JDK):
 *   cc -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -I src/main/native/linux \
 *      src/test/native/linux/nucleus_tao_egl_pacing_test.c -pthread -ldl -o /tmp/egl_pacing_test \
 *   && /tmp/egl_pacing_test
 */

#include "nucleus_tao_egl.c"

#include <fcntl.h>
#include <stdarg.h>

#define MAX_CALLBACKS 16
#define HIDDEN_PRESENTS 5

static int failures = 0;

static void check(int ok, const char *what) {
    if (ok) {
        printf("ok: %s\n", what);
    } else {
        fprintf(stderr, "FAIL: %s\n", what);
        failures++;
    }
}

/* ── Fake compositor and libwayland ─────────────────────────────────────── */

typedef struct {
    int   answered;  /* the compositor sent `done` */
    int   destroyed; /* the client dropped its proxy */
    void *data;
    void (*done)(void *, wl_proxy *, uint32_t);
} FakeCallback;

static FakeCallback callbacks[MAX_CALLBACKS];
static int requested;    /* wl_surface.frame requests so far */
static int swaps;
static int gtk_commits;
static int inside_swap;
static int scale_requests;
static int queued_scale;
static int buffer_scale = 1;
static int buffer_width = 101, buffer_height = 61;
static int next_width, next_height;
static int fail_swap;
static int (*retry)(void *);
static void *retry_data;
static int retry_count;
static int display_fd;   /* an eventfd, readable while `done` events wait */

static wl_proxy *fake_marshal_flags(wl_proxy *proxy, uint32_t opcode, const struct wl_interface *interface,
                                    uint32_t version, uint32_t flags, ...) {
    (void) proxy; (void) interface; (void) version; (void) flags;
    if (opcode == WL_SURFACE_SET_BUFFER_SCALE) {
        va_list args;
        va_start(args, flags);
        queued_scale = va_arg(args, int);
        va_end(args);
        scale_requests++;
        return NULL;
    }
    if (opcode == WL_SURFACE_COMMIT) {
        if (queued_scale) {
            check(buffer_width % queued_scale == 0 && buffer_height % queued_scale == 0,
                  "GTK commit is valid for the attached buffer");
            buffer_scale = queued_scale;
            queued_scale = 0;
        }
        gtk_commits++;
        check(!inside_swap, "GTK cannot commit between the frame request and swap");
        return NULL;
    }
    if (opcode != WL_SURFACE_FRAME || requested == MAX_CALLBACKS) {
        fprintf(stderr, "unexpected request %u\n", opcode);
        exit(1);
    }
    return (wl_proxy *) &callbacks[requested++];
}

static int fake_add_listener(wl_proxy *proxy, void (**listener)(void), void *data) {
    FakeCallback *cb = (FakeCallback *) proxy;
    cb->done = (void (*)(void *, wl_proxy *, uint32_t)) listener[0];
    cb->data = data;
    return 0;
}

static void fake_proxy_destroy(wl_proxy *proxy) { ((FakeCallback *) proxy)->destroyed = 1; }
static void fake_wrapper_destroy(void *wrapper) { (void) wrapper; }
static void fake_queue_destroy(wl_event_queue *q) { (void) q; }
static uint32_t fake_get_version(wl_proxy *proxy) { (void) proxy; return 4; }
static int  fake_prepare_read(wl_display *d, wl_event_queue *q) { (void) d; (void) q; return 0; }
static void fake_cancel_read(wl_display *d) { (void) d; }
static int  fake_flush(wl_display *d) { (void) d; return 0; }
static int  fake_get_fd(wl_display *d) { (void) d; return display_fd; }

static int fake_read_events(wl_display *d) {
    (void) d;
    uint64_t n;
    return read(display_fd, &n, sizeof(n)) == sizeof(n) ? 0 : -1;
}

/** Delivers `done` to answered callbacks; like libwayland, never to a destroyed proxy. */
static int fake_dispatch_pending(wl_display *d, wl_event_queue *q) {
    (void) d; (void) q;
    int n = 0;
    for (int i = 0; i < requested; ++i) {
        FakeCallback *cb = &callbacks[i];
        if (!cb->answered || cb->destroyed) continue;
        cb->done(cb->data, (wl_proxy *) cb, 0);
        n++;
    }
    return n;
}

static unsigned int fake_timeout_add(unsigned int delay, int (*callback)(void *), void *data) {
    check(delay > 0, "retry yields to the GTK event loop");
    retry = callback;
    retry_data = data;
    return ++retry_count;
}

static void fake_resize(wl_egl_window *window, int width, int height, int dx, int dy) {
    (void) window; (void) dx; (void) dy;
    next_width = width;
    next_height = height;
}

static EGLBoolean fake_swap_buffers(EGLDisplay d, EGLSurface s) {
    (void) d; (void) s;
    if (retry_data) {
        inside_swap = 1;
        after_gtk_paint(NULL, retry_data);
        after_gtk_paint(NULL, retry_data);
        inside_swap = 0;
    }
    swaps++;
    if (fail_swap) return EGL_FALSE;
    if (queued_scale) {
        buffer_scale = queued_scale;
        queued_scale = 0;
    }
    if (next_width) {
        buffer_width = next_width;
        buffer_height = next_height;
    }
    return EGL_TRUE;
}

static EGLBoolean fake_swap_with_damage(EGLDisplay d, EGLSurface s, const EGLint *rects, EGLint count) {
    (void) rects; (void) count;
    return fake_swap_buffers(d, s);
}

/** The surface is shown: the compositor answers every callback it still holds. */
static int answer_callbacks(void) {
    int n = 0;
    for (int i = 0; i < requested; ++i) {
        if (callbacks[i].answered) continue;
        callbacks[i].answered = 1;
        n++;
    }
    uint64_t one = 1;
    if (write(display_fd, &one, sizeof(one)) != sizeof(one)) exit(1);
    return n;
}

int main(void) {
    p_wl_proxy_marshal_flags            = fake_marshal_flags;
    p_wl_proxy_add_listener             = fake_add_listener;
    p_wl_proxy_destroy                  = fake_proxy_destroy;
    p_wl_proxy_get_version              = fake_get_version;
    p_wl_proxy_wrapper_destroy          = fake_wrapper_destroy;
    p_wl_event_queue_destroy            = fake_queue_destroy;
    p_wl_display_prepare_read_queue     = fake_prepare_read;
    p_wl_display_cancel_read            = fake_cancel_read;
    p_wl_display_read_events            = fake_read_events;
    p_wl_display_dispatch_queue_pending = fake_dispatch_pending;
    p_wl_display_flush                  = fake_flush;
    p_wl_display_get_fd                 = fake_get_fd;
    p_eglSwapBuffers                    = fake_swap_buffers;
    display_fd = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);

    EglAttachment att;
    memset(&att, 0, sizeof(att));
    att.own_pacing = 1;
    att.paced      = 1;
    att.wake_fd    = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    if (display_fd < 0 || att.wake_fd < 0) return 1;
    const jlong handle = (jlong) (uintptr_t) &att;
#define PRESENT() Java_dev_nucleusframework_window_tao_ffi_NativeTaoEglBridge_nativePresent(NULL, NULL, handle)

    PRESENT();
    check(requested == 1 && swaps == 1, "first present requests a frame callback");

    /* Hidden: nothing is answered, so each present waits for the timeout. */
    for (int i = 0; i < HIDDEN_PRESENTS; ++i) PRESENT();
    check(swaps == 1 + HIDDEN_PRESENTS, "hidden window keeps presenting");
    if (requested != 1) fprintf(stderr, "%d callbacks requested, want 1\n", requested);
    check(requested == 1, "hidden window requests no new frame callback");
    check(!callbacks[0].destroyed, "the pending callback is kept");

    /* Shown again: one `done`, then one new callback per frame. */
    check(answer_callbacks() == 1, "showing the window answers one callback");
    int before = requested;
    PRESENT();
    check(callbacks[0].destroyed && requested == before + 1, "the answered callback is released and a new one requested");
    answer_callbacks();
    PRESENT();
    check(requested == before + 2 && swaps == 3 + HIDDEN_PRESENTS, "pacing is back to one callback per frame");

    /* Teardown wakes the wait: no swap, no request. */
    Java_dev_nucleusframework_window_tao_ffi_NativeTaoEglBridge_nativeWakePresent(NULL, NULL, handle);
    PRESENT();
    check(requested == before + 2 && swaps == 3 + HIDDEN_PRESENTS, "a woken present neither swaps nor requests");

    /* Detach with that callback still unanswered. */
    FakeCallback *pending = (FakeCallback *) att.frame_cb;
    const int wake_fd = att.wake_fd;
    check(pending && !pending->answered && !pending->destroyed, "a callback is still pending at teardown");
    wl_pacing_destroy(&att);
    check(pending && pending->destroyed && !att.frame_cb, "teardown destroys the pending callback");
    check(att.wake_fd == -1 && fcntl(wake_fd, F_GETFD) == -1 && errno == EBADF, "teardown closes the wake fd");

    /* A paint racing the swap must return to the event loop, not wait on it.
     * Two paints share one retry, and the next frame can commit immediately. */
    att.paced = 0;
    att.gtk_frame_surface = (wl_proxy *) &att;
    if (pthread_mutex_init(&att.present_mutex, NULL) != 0) return 1;
    frame_timeout_add = fake_timeout_add;
    retry_data = &att;
    PRESENT();
    check(gtk_commits == 0 && retry_count == 1, "busy swap defers and coalesces GTK commits");
    check(retry && retry(retry_data) == 0 && gtk_commits == 1, "retry commits after the swap");
    after_gtk_paint(NULL, &att);
    check(gtk_commits == 2 && retry_count == 1, "idle surface commits inline");
    /* The old 101×61 buffer cannot be committed at scale 2. A GTK paint
     * after nativeResize must leave its scale alone until EGL swaps 102×62. */
    retry_data = NULL;
    att.wl_window = (wl_egl_window *) &att;
    att.wl_child_surface = (wl_proxy *) &att;
    p_wl_egl_window_resize = fake_resize;
    Java_dev_nucleusframework_window_tao_ffi_NativeTaoEglBridge_nativeResize(
        NULL, NULL, handle, 101, 61, 2.0f);
    check(next_width == 102 && next_height == 62, "resize aligns the new buffer");
    after_gtk_paint(NULL, &att);
    check(scale_requests == 0 && buffer_scale == 1, "paint before swap keeps the old scale");
    PRESENT();
    check(buffer_scale == 2 && buffer_width == 102 && buffer_height == 62,
          "ordinary swap applies the scale to the new buffer");

    /* A failed swap leaves the previous buffer attached. Its scale must
     * survive the next GTK commit and the resize must be retried. */
    Java_dev_nucleusframework_window_tao_ffi_NativeTaoEglBridge_nativeResize(
        NULL, NULL, handle, 99, 60, 3.0f);
    fail_swap = 1;
    PRESENT();
    after_gtk_paint(NULL, &att);
    check(buffer_scale == 2 && buffer_width == 102, "failed swap preserves the old buffer scale");
    fail_swap = 0;
    EGLint rects[] = {0, 0, 99, 60};
    att.swap_with_damage = fake_swap_with_damage;
    present_buffer(&att, rects, 1);
    check(buffer_scale == 3 && buffer_width == 99 && buffer_height == 60,
          "damage swap retries the pending scale");
    pthread_mutex_destroy(&att.present_mutex);
    close(display_fd);

    if (failures) {
        fprintf(stderr, "%d test(s) failed\n", failures);
        return 1;
    }
    printf("all frame pacing tests passed\n");
    return 0;
}
