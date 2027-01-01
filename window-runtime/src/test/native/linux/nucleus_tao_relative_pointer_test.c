/*
 * Linux, from window-runtime, JAVA_HOME = a JDK:
 * cc -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -I src/main/native/linux \
 *    src/test/native/linux/nucleus_tao_relative_pointer_test.c -ldl -o /tmp/relative_pointer_test
 * /tmp/relative_pointer_test
 *
 * Only the interface tables come from libwayland-client. A fake compositor
 * drives registry discovery, motion and cleanup without a display or GPU.
 */
#include "nucleus_tao_egl.c"
#include <assert.h>

static int display, queue, wrapper, registry, manager, pointer, stream;
static int supported, fail_listener, destroyed, manager_destroyed, queue_destroyed;
static int on_gtk_queue;
static void *registry_data;
static void (*announce)(void *, wl_proxy *, uint32_t, const char *, uint32_t);
static void (*motion)(void *, wl_proxy *, uint32_t, uint32_t, int32_t, int32_t, int32_t, int32_t);

static wl_event_queue *create_queue(wl_display *d) {
    assert(d == (wl_display *) &display);
    return (wl_event_queue *) &queue;
}

static void *create_wrapper(void *d) {
    assert(d == &display);
    return &wrapper;
}

static void destroy_wrapper(void *w) { assert(w == &wrapper); }
static void destroy_registry(wl_proxy *p) { assert(p == (wl_proxy *) &registry); }
static void destroy_queue(wl_event_queue *q) {
    assert(q == (wl_event_queue *) &queue);
    queue_destroyed++;
}

static uint32_t version(wl_proxy *p) { (void) p; return 1; }
static int flush(wl_display *d) { (void) d; return 0; }

static void set_queue(wl_proxy *p, wl_event_queue *q) {
    if (p == (wl_proxy *) &wrapper) assert(q == (wl_event_queue *) &queue);
    else {
        assert(p == (wl_proxy *) &manager && q == NULL);
        on_gtk_queue = 1;
    }
}

static wl_proxy *marshal(wl_proxy *p, uint32_t opcode, const struct wl_interface *iface,
                         uint32_t v, uint32_t flags, ...) {
    assert(v == 1);
    if (p == (wl_proxy *) &wrapper) {
        assert(opcode == WL_DISPLAY_GET_REGISTRY && iface == g_wl_registry_interface);
        return (wl_proxy *) &registry;
    }
    if (p == (wl_proxy *) &registry) {
        assert(opcode == WL_REGISTRY_BIND && iface == &relative_manager_interface);
        return (wl_proxy *) &manager;
    }
    if (p == (wl_proxy *) &manager && opcode == RELATIVE_GET_POINTER) {
        assert(on_gtk_queue && iface == &relative_interface);
        return (wl_proxy *) &stream;
    }
    assert(opcode == RELATIVE_DESTROY && flags == WL_MARSHAL_FLAG_DESTROY);
    if (p == (wl_proxy *) &manager) manager_destroyed++;
    else {
        assert(p == (wl_proxy *) &stream);
        destroyed++;
    }
    return NULL;
}

static int listen(wl_proxy *p, void (**listener)(void), void *data) {
    if (p == (wl_proxy *) &registry) {
        registry_data = data;
        announce = (typeof(announce)) listener[0];
        return 0;
    }
    assert(p == (wl_proxy *) &stream);
    motion = (typeof(motion)) listener[0];
    return fail_listener ? -1 : 0;
}

static int roundtrip(wl_display *d, wl_event_queue *q) {
    assert(d == (wl_display *) &display && q == (wl_event_queue *) &queue);
    announce(registry_data, (wl_proxy *) &registry, 1, "wl_compositor", 4);
    if (supported) announce(registry_data, (wl_proxy *) &registry, 2, "zwp_relative_pointer_manager_v1", 1);
    return 0;
}

int main(void) {
    g_libwlclient = dlopen("libwayland-client.so.0", RTLD_NOW | RTLD_LOCAL);
    assert(g_libwlclient);
    g_wl_registry_interface = dlsym(g_libwlclient, "wl_registry_interface");
    p_wl_display_create_queue = create_queue;
    p_wl_proxy_create_wrapper = create_wrapper;
    p_wl_proxy_wrapper_destroy = destroy_wrapper;
    p_wl_proxy_get_version = version;
    p_wl_proxy_set_queue = set_queue;
    p_wl_proxy_marshal_flags = marshal;
    p_wl_proxy_add_listener = listen;
    p_wl_display_roundtrip_queue = roundtrip;
    p_wl_proxy_destroy = destroy_registry;
    p_wl_event_queue_destroy = destroy_queue;
    p_wl_display_flush = flush;

    assert(!subscribe_relative_pointer((wl_display *) &display, &pointer));
    assert(queue_destroyed == 1 && manager_destroyed == 0 && destroyed == 0);
    supported = 1;
    fail_listener = 1;
    assert(!subscribe_relative_pointer((wl_display *) &display, &pointer));
    assert(queue_destroyed == 2 && manager_destroyed == 1 && destroyed == 1);
    fail_listener = 0;
    on_gtk_queue = 0;
    RelativePointer *state = subscribe_relative_pointer((wl_display *) &display, &pointer);
    assert(state && state->x == 0 && state->y == 0);
    assert(queue_destroyed == 3 && manager_destroyed == 2 && destroyed == 1);
    motion(state, (wl_proxy *) &stream, 0, 0, 384, -128, 99, 99);
    motion(state, (wl_proxy *) &stream, 0, 0, -64, 256, 99, 99);
    assert(state->x == 1.25 && state->y == 0.5);
    Java_dev_nucleusframework_window_tao_ffi_NativeTaoEglBridge_nativeDestroyRelativePointer(
        NULL, NULL, (jlong) (uintptr_t) state);
    assert(destroyed == 2);
    dlclose(g_libwlclient);
    puts("relative pointer discovery, motion and cleanup passed");
    return 0;
}
