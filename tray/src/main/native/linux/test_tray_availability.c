/*
 * Exercise the real asynchronous tray checks against a private D-Bus watcher
 * and a private X server. From this directory with JAVA_HOME set:
 * cc -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" test_tray_availability.c \
 *    nucleus_tray_xembed.c $(pkg-config --cflags --libs libsystemd x11) -ldl -pthread -lm -o /tmp/tray-test
 * dbus-run-session -- xvfb-run -a /tmp/tray-test
 */
#include "nucleus_tray_linux.c"
#include <X11/Xlib.h>
#include <assert.h>

static sd_bus *panel;
static int host, accept, requests, checks;
static char registration[128];

static int register_item(sd_bus_message *m, void *data, sd_bus_error *error) {
    (void)data; (void)error;
    const char *service;
    assert(sd_bus_message_read(m, "s", &service) > 0);
    requests++;
    if (accept) snprintf(registration, sizeof(registration), "%s", service);
    return sd_bus_reply_method_return(m, "");
}

static int get_property(sd_bus *bus, const char *path, const char *iface, const char *property,
                        sd_bus_message *reply, void *data, sd_bus_error *error) {
    (void)bus; (void)path; (void)iface; (void)data; (void)error;
    checks++;
    if (strcmp(property, "IsStatusNotifierHostRegistered") == 0) return sd_bus_message_append(reply, "b", host);
    int r = sd_bus_message_open_container(reply, 'a', "s");
    if (r >= 0 && *registration) r = sd_bus_message_append(reply, "s", registration);
    if (r >= 0) r = sd_bus_message_close_container(reply);
    return r;
}

static const sd_bus_vtable watcher[] = {
    SD_BUS_VTABLE_START(0),
    SD_BUS_METHOD("RegisterStatusNotifierItem", "s", "", register_item, SD_BUS_VTABLE_UNPRIVILEGED),
    SD_BUS_PROPERTY("IsStatusNotifierHostRegistered", "b", get_property, 0, 0),
    SD_BUS_PROPERTY("RegisteredStatusNotifierItems", "as", get_property, 0, 0),
    SD_BUS_VTABLE_END
};

static void start_panel(void) {
    assert(sd_bus_open_user(&panel) >= 0);
    assert(sd_bus_add_object_vtable(panel, NULL, WATCHER_PATH, WATCHER_IFACE, watcher, NULL) >= 0);
    assert(sd_bus_request_name(panel, WATCHER_BUS, 0) >= 0);
    registration[0] = 0;
}

static void pump(nt_tray *t, int ms) {
    int64_t end = now_ms() + ms;
    while (now_ms() < end) {
        if (panel) while (sd_bus_process(panel, NULL) > 0) {}
        while (sd_bus_process(t->bus, NULL) > 0) {}
        update_xembed(t);
        if (t->xembed) nt_xembed_dispatch(t->xembed);
        refresh_availability(t);
        usleep(2000);
    }
}

static void test_sni(void) {
    nt_state state = {0};
    nt_tray t = {.host = -1, .current = &state, .item_id = "test", .menu_path = MENU_PATH};
    t.wake_fd = eventfd(0, EFD_NONBLOCK);
    assert(t.wake_fd >= 0);
    snprintf(t.bus_name, sizeof(t.bus_name), "org.kde.StatusNotifierItem-%d-1", (int)getpid());
    assert(setenv("NUCLEUS_TRAY_XEMBED", "0", 1) == 0);
    start_panel();
    host = accept = 1;
    assert(open_bus(&t) == 0);
    pump(&t, 400);
    assert(requests == 1 && checks == 1 && !atomic_load(&t.observed));
    assert(!BRIDGE(nativeIsAvailable)(NULL, NULL, (jlong)(uintptr_t)&t));
    pump(&t, 550);
    assert(t.registered && !atomic_load(&t.available)); /* no decoded icon */
    state.icon.count = 1;
    pump(&t, 30);
    assert(atomic_load(&t.available));
    const char *unique;
    assert(sd_bus_get_unique_name(t.bus, &unique) >= 0);
    snprintf(registration, sizeof(registration), "%s@%s", unique, SNI_PATH);
    pump(&t, 350);
    assert(atomic_load(&t.available));
    accept = 0;
    snprintf(registration, sizeof(registration), "%s2", t.registered_name);
    pump(&t, 550);
    assert(!atomic_load(&t.available)); /* another item with a similar name */
    accept = 1;
    pump(&t, 800);
    assert(atomic_load(&t.available)); /* registration retried */
    host = 0;
    pump(&t, 550);
    assert(!atomic_load(&t.available)); /* watcher without a panel */
    host = 1;
    pump(&t, 550);
    assert(atomic_load(&t.available));
    panel = sd_bus_flush_close_unref(panel);
    pump(&t, 100);
    assert(!atomic_load(&t.available));
    start_panel();
    pump(&t, 800);
    assert(atomic_load(&t.available)); /* new watcher */
    cancel_watcher_calls(&t);
    sd_bus_flush_close_unref(t.bus);
    panel = sd_bus_flush_close_unref(panel);
    close(t.wake_fd);
    puts("SNI: idle, icon, identity, host loss, watcher restart and recovery passed");
}

static void test_xembed(void) {
    nt_xembed_events events = {0};
    nt_state state = {0};
    nt_xembed *x = nt_xembed_open(&events, "test");
    assert(x);
    nt_xembed_show(x, NULL, &state);
    nt_xembed_check(x);
    assert(!nt_xembed_available(x));
    Display *display = XOpenDisplay(NULL);
    assert(display);
    Window root = DefaultRootWindow(display);
    Window owner = XCreateSimpleWindow(display, root, 0, 0, 64, 32, 0, 0, 0);
    Atom selection = XInternAtom(display, "_NET_SYSTEM_TRAY_S0", False);
    XSetSelectionOwner(display, selection, owner, CurrentTime);
    XMapWindow(display, owner);
    XSync(display, False);
    nt_xembed_check(x);
    assert(!nt_xembed_available(x)); /* dock requested, no embedding yet */
    XEvent event;
    do { XNextEvent(display, &event); } while (event.type == SelectionClear);
    assert(event.type == ClientMessage);
    Window icon = (Window)event.xclient.data.l[2];
    XReparentWindow(display, icon, owner, 0, 0);
    XMapWindow(display, icon);
    XSync(display, False);
    nt_xembed_dispatch(x);
    nt_xembed_check(x);
    assert(nt_xembed_available(x));
    XUnmapWindow(display, owner);
    XSync(display, False);
    nt_xembed_check(x);
    assert(!nt_xembed_available(x));
    XMapWindow(display, owner);
    XSync(display, False);
    nt_xembed_check(x);
    assert(nt_xembed_available(x));
    XSetSelectionOwner(display, selection, None, CurrentTime);
    XSync(display, False);
    nt_xembed_check(x);
    assert(!nt_xembed_available(x));
    XSetSelectionOwner(display, selection, owner, CurrentTime);
    XSync(display, False);
    nt_xembed_check(x);
    do { XNextEvent(display, &event); } while (event.type == SelectionClear);
    assert(event.type == ClientMessage);
    icon = (Window)event.xclient.data.l[2];
    XReparentWindow(display, icon, owner, 0, 0);
    XMapWindow(display, icon);
    XSync(display, False);
    nt_xembed_dispatch(x);
    nt_xembed_check(x);
    assert(nt_xembed_available(x));
    nt_xembed_close(x);
    XCloseDisplay(display);
    puts("XEmbed: missing panel, pending dock, embedding, visibility, selection loss and redocking passed");
}

int main(void) {
    assert(matches_item(":1.2/StatusNotifierItem", ":1.2"));
    assert(matches_item(":1.2@/StatusNotifierItem", ":1.2"));
    assert(!matches_item(":1.20/StatusNotifierItem", ":1.2"));
    assert(!matches_item(":1.2/Other", ":1.2"));
    test_sni();
    test_xembed();
    return 0;
}
