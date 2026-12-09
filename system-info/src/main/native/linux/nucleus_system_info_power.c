// Power and session state, sleep / shutdown events and delay inhibitors on Linux.
//
// Sources (all D-Bus, through GDBus loaded with dlopen like the connectivity monitor):
//
//   logind (system bus) org.freedesktop.login1 /org/freedesktop/login1 .Manager
//     signal PrepareForSleep(b) / PrepareForShutdown(b)      true before, false after (or cancelled)
//     Inhibit("sleep"|"shutdown", who, why, "delay") -> h      held while the app has handlers
//     property InhibitDelayMaxUSec (t)                         the handlers' budget
//     session (GetSession("auto"), else user/self Display) .Session property LockedHint (b)
//   UPower (system bus) /org/freedesktop/UPower OnBattery (b),
//     /org/freedesktop/UPower/devices/DisplayDevice IsPresent (b), WarningLevel (u: 3 low .. 5 action)
//   power-profiles-daemon (system bus) org.freedesktop.UPower.PowerProfiles, else the older
//     net.hadess.PowerProfiles: ActiveProfile (s) == "power-saver"
//   xdg-desktop-portal (session bus) /org/freedesktop/portal/desktop
//     .PowerProfileMonitor property power-saver-enabled (b)    first inside a Flatpak
//     .Inhibit CreateMonitor -> StateChanged(o, a{sv}: screensaver-active b, session-state u)
//       session-state 1 running, 2 query-end (answered with QueryEndResponse), 3 ending
//
// One monitor thread per generation, with its own GMainContext (never the default one GTK and
// Tao iterate). stop() only posts a quit: the thread tears itself down and frees its state, so a
// stop issued from a Kotlin handler running inside one of this thread's callbacks cannot
// deadlock. Callbacks carry the generation; Kotlin drops those of a stopped one.
//
// Every state change is published as an int[] of POWER_SLOT_* values (PowerMonitor.kt); identical
// states are dropped here. Every PropertiesChanged / NameOwnerChanged of a watched service re-reads
// everything: a handful of calls, on a thread of our own.

#include "nucleus_system_info_common.h"
#include "../../../../../native-common/nucleus_jni.h"

#include <dlfcn.h>
#include <pthread.h>
#include <stdatomic.h>
#include <time.h>
#include "../jni/nucleus_system_info_jni.h"

// ---------------------------------------------------------------------------
// Minimal GLib / GIO declarations
// ---------------------------------------------------------------------------

typedef unsigned int       guint;
typedef unsigned int       guint32;
typedef int                gint;
typedef int                gboolean;
typedef unsigned long long guint64;
typedef void              *gpointer;

typedef struct _GError {
    guint32 domain;
    gint    code;
    char   *message;
} GError;

typedef struct _GVariant        GVariant;
typedef struct _GVariantType    GVariantType;
typedef struct _GDBusConnection GDBusConnection;
typedef struct _GMainContext    GMainContext;
typedef struct _GMainLoop       GMainLoop;
typedef struct _GSource         GSource;
typedef struct _GUnixFDList     GUnixFDList;

#define G_BUS_TYPE_SYSTEM 1
#define G_BUS_TYPE_SESSION 2
#define G_DBUS_CALL_FLAGS_NONE 0
#define G_DBUS_SIGNAL_FLAGS_NONE 0
#define CALL_TIMEOUT_MS 2000
#define G_IO_ERROR_TIMED_OUT 24

typedef void (*GDBusSignalCallback)(GDBusConnection *, const char *, const char *,
                                    const char *, const char *, GVariant *, gpointer);
typedef gboolean (*GSourceFunc)(gpointer);

typedef struct {
    GDBusConnection *(*bus_get_sync)(gint, gpointer, GError **);
    GVariant *(*call_sync)(GDBusConnection *, const char *, const char *, const char *,
                           const char *, GVariant *, const GVariantType *,
                           gint, gint, gpointer, GError **);
    GVariant *(*call_with_unix_fd_list_sync)(GDBusConnection *, const char *, const char *,
                                             const char *, const char *, GVariant *,
                                             const GVariantType *, gint, gint, GUnixFDList *,
                                             GUnixFDList **, gpointer, GError **);
    gint (*unix_fd_list_get)(GUnixFDList *, gint, GError **);
    const char *(*get_unique_name)(GDBusConnection *);
    guint (*signal_subscribe)(GDBusConnection *, const char *, const char *, const char *,
                              const char *, const char *, gint, GDBusSignalCallback,
                              gpointer, gpointer);
    void (*signal_unsubscribe)(GDBusConnection *, guint);
    GVariant *(*variant_new)(const char *, ...);
    GVariant *(*variant_new_parsed)(const char *, ...);
    void (*variant_get)(GVariant *, const char *, ...);
    gboolean (*variant_lookup)(GVariant *, const char *, const char *, ...);
    GVariant *(*variant_get_child_value)(GVariant *, gint);
    GVariant *(*variant_get_variant)(GVariant *);
    gboolean (*variant_is_of_type)(GVariant *, const GVariantType *);
    const char *(*variant_get_string)(GVariant *, gpointer);
    gboolean (*variant_get_boolean)(GVariant *);
    guint32 (*variant_get_uint32)(GVariant *);
    guint64 (*variant_get_uint64)(GVariant *);
    void (*variant_unref)(GVariant *);
    GVariant *(*variant_ref_sink)(GVariant *);
    const GVariantType *(*variant_type_checked)(const char *);
    void (*object_unref)(gpointer);
    void (*error_free)(GError *);
    guint32 (*io_error_quark)(void);
    GMainContext *(*main_context_new)(void);
    void (*main_context_unref)(GMainContext *);
    void (*main_context_push_thread_default)(GMainContext *);
    void (*main_context_pop_thread_default)(GMainContext *);
    GMainLoop *(*main_loop_new)(GMainContext *, gboolean);
    void (*main_loop_run)(GMainLoop *);
    void (*main_loop_quit)(GMainLoop *);
    void (*main_loop_unref)(GMainLoop *);
    gboolean (*main_context_iteration)(GMainContext *, gboolean);
    GSource *(*idle_source_new)(void);
    void (*source_set_callback)(GSource *, GSourceFunc, gpointer, gpointer);
    guint (*source_attach)(GSource *, GMainContext *);
    void (*source_unref)(GSource *);
} Gio;

static Gio gio;
static int gio_ok;
static pthread_once_t gio_once = PTHREAD_ONCE_INIT;

#define LOAD(field, symbol) \
    if (!(*(void **)&gio.field = dlsym(lib, symbol))) return;

// Loaded once and never unloaded, as in the connectivity monitor: GDBus keeps a worker thread.
static void loadGio(void) {
    void *lib = dlopen("libgio-2.0.so.0", RTLD_LAZY | RTLD_LOCAL);
    if (!lib) return;
    LOAD(bus_get_sync, "g_bus_get_sync")
    LOAD(call_sync, "g_dbus_connection_call_sync")
    LOAD(call_with_unix_fd_list_sync, "g_dbus_connection_call_with_unix_fd_list_sync")
    LOAD(unix_fd_list_get, "g_unix_fd_list_get")
    LOAD(get_unique_name, "g_dbus_connection_get_unique_name")
    LOAD(signal_subscribe, "g_dbus_connection_signal_subscribe")
    LOAD(signal_unsubscribe, "g_dbus_connection_signal_unsubscribe")
    LOAD(variant_new, "g_variant_new")
    LOAD(variant_new_parsed, "g_variant_new_parsed")
    LOAD(variant_get, "g_variant_get")
    LOAD(variant_lookup, "g_variant_lookup")
    LOAD(variant_get_child_value, "g_variant_get_child_value")
    LOAD(variant_get_variant, "g_variant_get_variant")
    LOAD(variant_is_of_type, "g_variant_is_of_type")
    LOAD(variant_get_string, "g_variant_get_string")
    LOAD(variant_get_boolean, "g_variant_get_boolean")
    LOAD(variant_get_uint32, "g_variant_get_uint32")
    LOAD(variant_get_uint64, "g_variant_get_uint64")
    LOAD(variant_unref, "g_variant_unref")
    LOAD(variant_ref_sink, "g_variant_ref_sink")
    LOAD(variant_type_checked, "g_variant_type_checked_")
    LOAD(object_unref, "g_object_unref")
    LOAD(error_free, "g_error_free")
    LOAD(io_error_quark, "g_io_error_quark")
    LOAD(main_context_new, "g_main_context_new")
    LOAD(main_context_unref, "g_main_context_unref")
    LOAD(main_context_push_thread_default, "g_main_context_push_thread_default")
    LOAD(main_context_pop_thread_default, "g_main_context_pop_thread_default")
    LOAD(main_loop_new, "g_main_loop_new")
    LOAD(main_loop_run, "g_main_loop_run")
    LOAD(main_loop_quit, "g_main_loop_quit")
    LOAD(main_loop_unref, "g_main_loop_unref")
    LOAD(main_context_iteration, "g_main_context_iteration")
    LOAD(idle_source_new, "g_idle_source_new")
    LOAD(source_set_callback, "g_source_set_callback")
    LOAD(source_attach, "g_source_attach")
    LOAD(source_unref, "g_source_unref")
    gio_ok = 1;
}

static int ensureGio(void) {
    pthread_once(&gio_once, loadGio);
    return gio_ok;
}

// ---------------------------------------------------------------------------
// State model, shared with Kotlin (PowerMonitor.kt: POWER_SLOT_*, PowerCapability ordinals)
// ---------------------------------------------------------------------------

#define SLOT_SOURCE        0
#define SLOT_BATTERY_LOW   1
#define SLOT_LOW_POWER     2
#define SLOT_LOCKED        3
#define SLOT_DISPLAY_ON    4
#define SLOT_THERMAL       5
#define SLOT_CAPABILITIES  6
#define SLOT_COUNT         7

#define SOURCE_UNKNOWN 0
#define SOURCE_AC      1
#define SOURCE_BATTERY 2

#define CAP_SUSPEND_EVENTS    (1 << 0)
#define CAP_SUSPEND_HANDLERS  (1 << 1)
#define CAP_SHUTDOWN_EVENTS   (1 << 2)
#define CAP_SHUTDOWN_HANDLERS (1 << 3)
#define CAP_POWER_SOURCE      (1 << 4)
#define CAP_BATTERY_LOW       (1 << 5)
#define CAP_LOW_POWER_MODE    (1 << 6)
#define CAP_SCREEN_LOCK       (1 << 7)

// Event kinds (PowerMonitor.kt: POWER_EVENT_*).
#define EVENT_RESUMED            2
#define EVENT_SHUTDOWN_CANCELLED 4

#define LOGIN_BUS     "org.freedesktop.login1"
#define LOGIN_PATH    "/org/freedesktop/login1"
#define LOGIN_MANAGER "org.freedesktop.login1.Manager"
#define LOGIN_SESSION "org.freedesktop.login1.Session"
#define LOGIN_USER    "org.freedesktop.login1.User"
#define UPOWER_BUS    "org.freedesktop.UPower"
#define UPOWER_PATH   "/org/freedesktop/UPower"
#define UPOWER_DEVICE_PATH "/org/freedesktop/UPower/devices/DisplayDevice"
#define UPOWER_DEVICE "org.freedesktop.UPower.Device"
#define PPD_BUS       "org.freedesktop.UPower.PowerProfiles"
#define PPD_PATH      "/org/freedesktop/UPower/PowerProfiles"
#define PPD_OLD_BUS   "net.hadess.PowerProfiles"
#define PPD_OLD_PATH  "/net/hadess/PowerProfiles"
#define PORTAL_BUS    "org.freedesktop.portal.Desktop"
#define PORTAL_PATH   "/org/freedesktop/portal/desktop"
#define PORTAL_PROFILE "org.freedesktop.portal.PowerProfileMonitor"
#define PORTAL_INHIBIT "org.freedesktop.portal.Inhibit"
#define PORTAL_REQUEST "org.freedesktop.portal.Request"
#define PORTAL_SESSION "org.freedesktop.portal.Session"
#define PROPS_IFACE   "org.freedesktop.DBus.Properties"
#define DBUS_BUS      "org.freedesktop.DBus"
#define DBUS_PATH     "/org/freedesktop/DBus"

// Portal Inhibit monitor session states.
#define SESSION_RUNNING   1
#define SESSION_QUERY_END 2
#define SESSION_ENDING    3

// What logind's InhibitDelayMaxUSec grants is shortened by this margin, so the handlers' budget
// ends before logind stops waiting; the portal's logout query gets a fixed budget.
#define DELAY_MARGIN_MS      500
#define DELAY_DEFAULT_MS     5000
#define DELAY_CAP_MS         30000
#define PORTAL_QUERY_END_MS  4000

// A synchronous call; when it fails, *timed_out (if given) says whether only the reply was
// missing, i.e. the peer may still act on the call later.
static GVariant *callTimed(GDBusConnection *conn, const char *name, const char *path,
                           const char *iface, const char *method, GVariant *params,
                           const char *reply_type, int *timed_out) {
    if (timed_out) *timed_out = 0;
    if (!conn) {
        // A floating parameter tuple would leak: sink it, then drop it.
        if (params) gio.variant_unref(gio.variant_ref_sink(params));
        return NULL;
    }
    GError *error = NULL;
    GVariant *result = gio.call_sync(conn, name, path, iface, method, params,
                                     reply_type ? gio.variant_type_checked(reply_type) : NULL,
                                     G_DBUS_CALL_FLAGS_NONE, CALL_TIMEOUT_MS, NULL, &error);
    if (!result && error) {
        if (timed_out) {
            *timed_out = error->domain == gio.io_error_quark() && error->code == G_IO_ERROR_TIMED_OUT;
        }
        gio.error_free(error);
    }
    return result;
}

static GVariant *call(GDBusConnection *conn, const char *name, const char *path,
                      const char *iface, const char *method, GVariant *params,
                      const char *reply_type) {
    return callTimed(conn, name, path, iface, method, params, reply_type, NULL);
}

// Properties.Get; returns the inner value (caller unrefs) or NULL.
static GVariant *getProperty(GDBusConnection *conn, const char *name, const char *path,
                             const char *iface, const char *property) {
    if (!conn) return NULL;
    GVariant *result = call(conn, name, path, PROPS_IFACE, "Get",
                            gio.variant_new("(ss)", iface, property), "(v)");
    if (!result) return NULL;
    GVariant *boxed = gio.variant_get_child_value(result, 0);
    GVariant *value = gio.variant_get_variant(boxed);
    gio.variant_unref(boxed);
    gio.variant_unref(result);
    return value;
}

static int getBool(GDBusConnection *conn, const char *name, const char *path,
                   const char *iface, const char *property, int *out) {
    GVariant *value = getProperty(conn, name, path, iface, property);
    if (!value) return 0;
    int ok = gio.variant_is_of_type(value, gio.variant_type_checked("b"));
    if (ok) *out = gio.variant_get_boolean(value) ? 1 : 0;
    gio.variant_unref(value);
    return ok;
}

static int getUint32(GDBusConnection *conn, const char *name, const char *path,
                     const char *iface, const char *property, guint32 *out) {
    GVariant *value = getProperty(conn, name, path, iface, property);
    if (!value) return 0;
    int ok = gio.variant_is_of_type(value, gio.variant_type_checked("u"));
    if (ok) *out = gio.variant_get_uint32(value);
    gio.variant_unref(value);
    return ok;
}

static int getUint64(GDBusConnection *conn, const char *name, const char *path,
                     const char *iface, const char *property, guint64 *out) {
    GVariant *value = getProperty(conn, name, path, iface, property);
    if (!value) return 0;
    int ok = gio.variant_is_of_type(value, gio.variant_type_checked("t"));
    if (ok) *out = gio.variant_get_uint64(value);
    gio.variant_unref(value);
    return ok;
}

// Copies a string property into out (size n); 0 when absent.
static int getString(GDBusConnection *conn, const char *name, const char *path,
                     const char *iface, const char *property, char *out, size_t n) {
    GVariant *value = getProperty(conn, name, path, iface, property);
    if (!value) return 0;
    int ok = gio.variant_is_of_type(value, gio.variant_type_checked("s"));
    if (ok) snprintf(out, n, "%s", gio.variant_get_string(value, NULL));
    gio.variant_unref(value);
    return ok;
}

static GDBusConnection *bus(int type) {
    GError *error = NULL;
    GDBusConnection *conn = gio.bus_get_sync(type, NULL, &error);
    if (!conn && error) gio.error_free(error);
    return conn;
}

// ---------------------------------------------------------------------------
// Reading the state
// ---------------------------------------------------------------------------

typedef struct {
    GDBusConnection *system;
    GDBusConnection *session;
    int sandboxed;
    char session_path[256];   // logind session whose LockedHint we read, "" when none
    int portal_locked;        // -1 until the portal's Inhibit monitor reported it
    int portal_monitor;       // the portal's Inhibit monitor is up
} Sources;

// The logind session of this process, or the user's display session; "" when none (sandboxed:
// logind would resolve the D-Bus proxy, not us).
static void resolveSession(Sources *s) {
    s->session_path[0] = 0;
    if (s->sandboxed || !s->system) return;
    GVariant *result = call(s->system, LOGIN_BUS, LOGIN_PATH, LOGIN_MANAGER, "GetSession",
                            gio.variant_new("(s)", "auto"), "(o)");
    if (result) {
        const char *path = NULL;
        gio.variant_get(result, "(&o)", &path);
        if (path) snprintf(s->session_path, sizeof(s->session_path), "%s", path);
        gio.variant_unref(result);
        return;
    }
    // Not in a session (a systemd --user service, a terminal over SSH): the user's display session.
    GVariant *display = getProperty(s->system, LOGIN_BUS, LOGIN_PATH "/user/self", LOGIN_USER, "Display");
    if (display) {
        if (gio.variant_is_of_type(display, gio.variant_type_checked("(so)"))) {
            const char *id = NULL, *path = NULL;
            gio.variant_get(display, "(&s&o)", &id, &path);
            if (path && id && id[0]) snprintf(s->session_path, sizeof(s->session_path), "%s", path);
        }
        gio.variant_unref(display);
    }
}

static int lowPowerFromProfiles(GDBusConnection *system, int *out) {
    char profile[64];
    if (getString(system, PPD_BUS, PPD_PATH, PPD_BUS, "ActiveProfile", profile, sizeof(profile)) ||
        getString(system, PPD_OLD_BUS, PPD_OLD_PATH, PPD_OLD_BUS, "ActiveProfile", profile, sizeof(profile))) {
        *out = strcmp(profile, "power-saver") == 0;
        return 1;
    }
    return 0;
}

static int lowPowerFromPortal(GDBusConnection *session, int *out) {
    return getBool(session, PORTAL_BUS, PORTAL_PATH, PORTAL_PROFILE, "power-saver-enabled", out);
}

static void readState(const Sources *s, jint *v) {
    v[SLOT_SOURCE] = SOURCE_UNKNOWN;
    v[SLOT_BATTERY_LOW] = -1;
    v[SLOT_LOW_POWER] = -1;
    v[SLOT_LOCKED] = -1;
    v[SLOT_DISPLAY_ON] = -1;
    v[SLOT_THERMAL] = -1;
    int caps = 0;

    guint64 delay = 0;
    if (getUint64(s->system, LOGIN_BUS, LOGIN_PATH, LOGIN_MANAGER, "InhibitDelayMaxUSec", &delay)) {
        caps |= CAP_SUSPEND_EVENTS | CAP_SUSPEND_HANDLERS | CAP_SHUTDOWN_EVENTS | CAP_SHUTDOWN_HANDLERS;
    }

    int on_battery = 0;
    if (getBool(s->system, UPOWER_BUS, UPOWER_PATH, UPOWER_BUS, "OnBattery", &on_battery)) {
        v[SLOT_SOURCE] = on_battery ? SOURCE_BATTERY : SOURCE_AC;
        caps |= CAP_POWER_SOURCE;
    }
    guint32 warning = 0;
    int present = 0;
    if (getUint32(s->system, UPOWER_BUS, UPOWER_DEVICE_PATH, UPOWER_DEVICE, "WarningLevel", &warning)) {
        getBool(s->system, UPOWER_BUS, UPOWER_DEVICE_PATH, UPOWER_DEVICE, "IsPresent", &present);
        // UpDeviceLevel: 3 low, 4 critical, 5 action. Nothing present (a desktop) is never low.
        v[SLOT_BATTERY_LOW] = present && warning >= 3 ? 1 : 0;
        caps |= CAP_BATTERY_LOW;
    }

    // GLib's GPowerProfileMonitor order: the portal inside a sandbox, the daemon outside.
    int low = 0;
    int found = s->sandboxed
        ? (lowPowerFromPortal(s->session, &low) || lowPowerFromProfiles(s->system, &low))
        : (lowPowerFromProfiles(s->system, &low) || lowPowerFromPortal(s->session, &low));
    if (found) {
        v[SLOT_LOW_POWER] = low;
        caps |= CAP_LOW_POWER_MODE;
    }

    int locked = 0;
    if (s->session_path[0] &&
        getBool(s->system, LOGIN_BUS, s->session_path, LOGIN_SESSION, "LockedHint", &locked)) {
        v[SLOT_LOCKED] = locked;
        caps |= CAP_SCREEN_LOCK;
    } else if (s->portal_locked >= 0) {
        v[SLOT_LOCKED] = s->portal_locked;
        caps |= CAP_SCREEN_LOCK;
    }
    if (s->portal_monitor) caps |= CAP_SHUTDOWN_EVENTS | CAP_SHUTDOWN_HANDLERS;

    v[SLOT_CAPABILITIES] = caps;
}

static jintArray toJava(JNIEnv *env, const jint *values) {
    jintArray array = (*env)->NewIntArray(env, SLOT_COUNT);
    if (array) (*env)->SetIntArrayRegion(env, array, 0, SLOT_COUNT, values);
    return array;
}

JNIEXPORT jintArray JNICALL
Java_dev_nucleusframework_systeminfo_linux_NativeLinuxSystemInfoBridge_nativeQueryPower(
    JNIEnv *env, jclass clazz, jboolean sandboxed) {
    (void)clazz;
    jint values[SLOT_COUNT];
    Sources s;
    memset(&s, 0, sizeof(s));
    s.sandboxed = sandboxed == JNI_TRUE;
    s.portal_locked = -1;
    if (ensureGio()) {
        s.system = bus(G_BUS_TYPE_SYSTEM);
        s.session = bus(G_BUS_TYPE_SESSION);
        resolveSession(&s);
    }
    if (gio_ok) {
        readState(&s, values);
    } else {
        for (int i = 0; i < SLOT_COUNT; i++) values[i] = -1;
        values[SLOT_SOURCE] = SOURCE_UNKNOWN;
        values[SLOT_CAPABILITIES] = 0;
    }
    if (s.system) gio.object_unref(s.system);
    if (s.session) gio.object_unref(s.session);
    return toJava(env, values);
}

// ---------------------------------------------------------------------------
// Monitor
// ---------------------------------------------------------------------------

typedef struct {
    JavaVM *jvm;
    jclass bridge;              // global ref
    jmethodID on_state;         // (J[I)V
    jmethodID on_event;         // (JIJ)V
    jmethodID on_suspending;    // (JJ)V
    jmethodID on_shutting_down; // (JJ)V
    jlong generation;
    char who[128];

    GMainContext *context;
    GMainLoop *loop;
    JNIEnv *env;                // the monitor thread's, used on it only

    Sources src;
    guint subs[16];
    GDBusConnection *sub_conns[16];
    int sub_count;
    guint session_sub;          // PropertiesChanged of the logind session, 0 when none

    // Delay inhibitors: wanted by Kotlin (any thread), held on the monitor thread.
    atomic_int want_sleep;
    atomic_int want_shutdown;
    int sleep_fd;
    int shutdown_fd;
    long delay_budget_ms;

    int suspending;             // between PrepareForSleep(true) and (false)
    long long suspended_at_ns;  // boottime - monotonic at PrepareForSleep(true)
    int has_suspend_mark;       // suspended_at_ns is set (the lead can read slightly negative)
    int ending;                 // the session end was announced and not called off
    int closed;                 // the loop ended: idles still pending must do nothing
    int publish_pending;        // a coalesced re-read is queued

    char portal_session[256];   // the Inhibit monitor's session handle, "" when none
    char portal_request[256];
    guint portal_response_sub;

    jint last[SLOT_COUNT];
    int has_last;
} Monitor;

// Guarded by Kotlin: start, stop and setInhibitors are serialized by PowerMonitor's lock.
static Monitor *current;

static void publishState(Monitor *m) {
    jint values[SLOT_COUNT];
    readState(&m->src, values);
    if (m->has_last && memcmp(values, m->last, sizeof(values)) == 0) return;
    memcpy(m->last, values, sizeof(values));
    m->has_last = 1;
    jintArray array = toJava(m->env, values);
    if (!array) {
        nucleus_jni_clear_exception(m->env);
        return;
    }
    (*m->env)->CallStaticVoidMethod(m->env, m->bridge, m->on_state, m->generation, array);
    nucleus_jni_clear_exception(m->env);
    (*m->env)->DeleteLocalRef(m->env, array);
}

static void publishEvent(Monitor *m, int kind, jlong value) {
    (*m->env)->CallStaticVoidMethod(m->env, m->bridge, m->on_event, m->generation, (jint)kind, value);
    nucleus_jni_clear_exception(m->env);
}

// Time the machine spent suspended is CLOCK_BOOTTIME's lead over CLOCK_MONOTONIC.
static long long suspendedClockNs(void) {
    struct timespec boot, mono;
    clock_gettime(CLOCK_BOOTTIME, &boot);
    clock_gettime(CLOCK_MONOTONIC, &mono);
    return (boot.tv_sec - mono.tv_sec) * 1000000000LL + (boot.tv_nsec - mono.tv_nsec);
}

static long delayBudget(Monitor *m) {
    guint64 delay_us = 0;
    long budget = DELAY_DEFAULT_MS;
    if (getUint64(m->src.system, LOGIN_BUS, LOGIN_PATH, LOGIN_MANAGER, "InhibitDelayMaxUSec", &delay_us)) {
        budget = (long)(delay_us / 1000);
    }
    if (budget > DELAY_CAP_MS) budget = DELAY_CAP_MS;
    budget -= DELAY_MARGIN_MS;
    return budget > 0 ? budget : 0;
}

static int takeInhibitor(Monitor *m, const char *what) {
    if (!m->src.system) return -1;
    GUnixFDList *fds = NULL;
    GError *error = NULL;
    const char *why = strcmp(what, "sleep") == 0
        ? "Finishing work before the system sleeps"
        : "Finishing work before the session ends";
    GVariant *result = gio.call_with_unix_fd_list_sync(
        m->src.system, LOGIN_BUS, LOGIN_PATH, LOGIN_MANAGER, "Inhibit",
        gio.variant_new("(ssss)", what, m->who, why, "delay"),
        gio.variant_type_checked("(h)"), G_DBUS_CALL_FLAGS_NONE, CALL_TIMEOUT_MS,
        NULL, &fds, NULL, &error);
    if (!result) {
        if (error) gio.error_free(error);
        return -1;
    }
    gint index = -1;
    gio.variant_get(result, "(h)", &index);
    gio.variant_unref(result);
    int fd = -1;
    if (fds) {
        GError *fd_error = NULL;
        fd = gio.unix_fd_list_get(fds, index, &fd_error);  // a dup: ours to close
        if (fd < 0 && fd_error) gio.error_free(fd_error);
        gio.object_unref(fds);
    }
    return fd;
}

static void releaseFd(int *fd) {
    if (*fd >= 0) {
        close(*fd);
        *fd = -1;
    }
}

// Brings the held inhibitors in line with what Kotlin wants. Never takes one while the matching
// transition is in flight: logind does not wait on a lock taken after it announced it.
static void syncInhibitors(Monitor *m) {
    int sleep_wanted = atomic_load(&m->want_sleep);
    int shutdown_wanted = atomic_load(&m->want_shutdown);
    if (!sleep_wanted) releaseFd(&m->sleep_fd);
    else if (m->sleep_fd < 0 && !m->suspending) m->sleep_fd = takeInhibitor(m, "sleep");
    if (!shutdown_wanted) releaseFd(&m->shutdown_fd);
    else if (m->shutdown_fd < 0 && !m->ending) m->shutdown_fd = takeInhibitor(m, "shutdown");
    m->delay_budget_ms = delayBudget(m);
}

static gboolean syncInhibitorsIdle(gpointer data) {
    Monitor *m = (Monitor *)data;
    if (!m->closed) syncInhibitors(m);
    return 0;  // G_SOURCE_REMOVE
}

static void callHandlers(Monitor *m, jmethodID method, long budget_ms) {
    (*m->env)->CallStaticVoidMethod(m->env, m->bridge, method, m->generation, (jlong)budget_ms);
    nucleus_jni_clear_exception(m->env);
}

static void beginShutdown(Monitor *m, long budget_ms) {
    if (m->ending) return;
    m->ending = 1;
    callHandlers(m, m->on_shutting_down, budget_ms);
}

static void cancelShutdown(Monitor *m) {
    if (!m->ending) return;
    m->ending = 0;
    publishEvent(m, EVENT_SHUTDOWN_CANCELLED, 0);
    syncInhibitors(m);
}

static void onPrepareForSleep(Monitor *m, int start) {
    if (start) {
        if (m->suspending) return;
        m->suspending = 1;
        m->suspended_at_ns = suspendedClockNs();
        m->has_suspend_mark = 1;
        // The handlers run within the budget only while our lock holds logind back.
        callHandlers(m, m->on_suspending, m->sleep_fd >= 0 ? m->delay_budget_ms : 0);
        releaseFd(&m->sleep_fd);
    } else {
        long long slept = -1;
        if (m->suspending && m->has_suspend_mark) {
            slept = (suspendedClockNs() - m->suspended_at_ns) / 1000000LL;
            if (slept < 0) slept = 0;
        }
        m->suspending = 0;
        m->has_suspend_mark = 0;
        publishEvent(m, EVENT_RESUMED, (jlong)slept);
        syncInhibitors(m);
        publishState(m);
    }
}

static void onPrepareForShutdown(Monitor *m, int start) {
    if (start) {
        beginShutdown(m, m->shutdown_fd >= 0 ? m->delay_budget_ms : 0);
        releaseFd(&m->shutdown_fd);
    } else {
        cancelShutdown(m);
    }
}

static void subscribeSession(Monitor *m);

// A watched service appeared, went away or restarted: its locks and session are gone with it.
// [owner] is the new owner, "" when the name was lost: the locks are taken again only from a
// logind that is there to give them.
static void onOwnerChanged(Monitor *m, const char *name, const char *owner) {
    if (strcmp(name, LOGIN_BUS) == 0) {
        releaseFd(&m->sleep_fd);
        releaseFd(&m->shutdown_fd);
        // A new logind has no sleep pending: the PrepareForSleep(false) of the old one never
        // comes, so the episode ends here (duration unknown), else the lock is never taken again.
        // A shutdown under way is left alone: it may be the portal's logout, and the machine is
        // going down anyway.
        if (m->suspending) {
            m->suspending = 0;
            m->has_suspend_mark = 0;
            publishEvent(m, EVENT_RESUMED, -1);
        }
        if (owner && owner[0]) {
            resolveSession(&m->src);
            subscribeSession(m);
            syncInhibitors(m);
        }
    }
    publishState(m);
}

static void onPortalState(Monitor *m, GVariant *params) {
    if (!gio.variant_is_of_type(params, gio.variant_type_checked("(oa{sv})"))) return;
    const char *handle = NULL;
    GVariant *state = NULL;
    gio.variant_get(params, "(&o@a{sv})", &handle, &state);
    if (m->portal_session[0] && handle && strcmp(handle, m->portal_session) != 0) {
        gio.variant_unref(state);
        return;
    }
    gboolean active = 0;
    guint32 session_state = 0;
    if (gio.variant_lookup(state, "screensaver-active", "b", &active)) m->src.portal_locked = active ? 1 : 0;
    gio.variant_lookup(state, "session-state", "u", &session_state);
    gio.variant_unref(state);
    publishState(m);

    if (session_state == SESSION_QUERY_END || session_state == SESSION_ENDING) {
        int query = session_state == SESSION_QUERY_END && !m->ending;
        beginShutdown(m, query && atomic_load(&m->want_shutdown) ? PORTAL_QUERY_END_MS : 0);
        // The portal waits for every monitor's answer: always give it, handlers or not.
        if (query && handle) {
            GVariant *ok = call(m->src.session, PORTAL_BUS, PORTAL_PATH, PORTAL_INHIBIT, "QueryEndResponse",
                                gio.variant_new("(o)", handle), NULL);
            if (ok) gio.variant_unref(ok);
        }
    } else if (session_state == SESSION_RUNNING) {
        cancelShutdown(m);
    }
}

static void onPortalResponse(GDBusConnection *conn, const char *sender, const char *path,
                             const char *iface, const char *member, GVariant *params, gpointer data) {
    (void)conn; (void)sender; (void)path; (void)iface; (void)member;
    Monitor *m = (Monitor *)data;
    guint32 response = 2;
    if (gio.variant_is_of_type(params, gio.variant_type_checked("(ua{sv})"))) {
        GVariant *results = NULL;
        gio.variant_get(params, "(u@a{sv})", &response, &results);
        if (results) gio.variant_unref(results);
    }
    if (m->portal_response_sub) {
        gio.signal_unsubscribe(m->src.session, m->portal_response_sub);
        m->portal_response_sub = 0;
    }
    if (response == 0) {
        m->src.portal_monitor = 1;
    } else {
        m->portal_session[0] = 0;
    }
    publishState(m);
}

// Unique name ":1.42" -> "1_42", as the portal spells request and session paths.
static void senderToken(GDBusConnection *conn, char *out, size_t n) {
    const char *unique = gio.get_unique_name(conn);
    size_t j = 0;
    for (size_t i = 0; unique && unique[i] && j + 1 < n; i++) {
        if (unique[i] == ':') continue;
        out[j++] = unique[i] == '.' ? '_' : unique[i];
    }
    out[j] = 0;
}

static void startPortalMonitor(Monitor *m) {
    if (!m->src.session) return;
    char sender[128];
    char token[64];
    senderToken(m->src.session, sender, sizeof(sender));
    snprintf(token, sizeof(token), "nucleus_power_%d_%lld", (int)getpid(), (long long)m->generation);
    snprintf(m->portal_request, sizeof(m->portal_request), PORTAL_PATH "/request/%s/%s", sender, token);
    snprintf(m->portal_session, sizeof(m->portal_session), PORTAL_PATH "/session/%s/%s", sender, token);
    // Subscribed before the call, so the Response cannot be missed.
    m->portal_response_sub = gio.signal_subscribe(m->src.session, PORTAL_BUS, PORTAL_REQUEST, "Response",
                                                  m->portal_request, NULL, G_DBUS_SIGNAL_FLAGS_NONE,
                                                  onPortalResponse, m, NULL);
    GVariant *params = gio.variant_new_parsed(
        "(%s, {'handle_token': <%s>, 'session_handle_token': <%s>})", "", token, token);
    int timed_out = 0;
    GVariant *result = callTimed(m->src.session, PORTAL_BUS, PORTAL_PATH, PORTAL_INHIBIT, "CreateMonitor",
                                 params, "(o)", &timed_out);
    // Only the reply was late: the portal may still create the monitor and answer through the
    // Response we listen to, so the request stays pending and stop() closes it (a slow portal
    // otherwise kept a monitor nobody would close).
    if (!result && timed_out) return;
    if (!result) {
        gio.signal_unsubscribe(m->src.session, m->portal_response_sub);
        m->portal_response_sub = 0;
        m->portal_session[0] = 0;
        return;
    }
    gio.variant_unref(result);
}

static void stopPortalMonitor(Monitor *m) {
    if (m->portal_response_sub) {
        // Still waiting for the Response: cancel the request, or the portal keeps a monitor for a
        // connection (the shared session bus) that outlives this generation.
        gio.signal_unsubscribe(m->src.session, m->portal_response_sub);
        m->portal_response_sub = 0;
        GVariant *ok = call(m->src.session, PORTAL_BUS, m->portal_request, PORTAL_REQUEST, "Close", NULL, NULL);
        if (ok) gio.variant_unref(ok);
    }
    if (m->portal_session[0]) {
        GVariant *ok = call(m->src.session, PORTAL_BUS, m->portal_session, PORTAL_SESSION, "Close", NULL, NULL);
        if (ok) gio.variant_unref(ok);
    }
    m->portal_session[0] = 0;
    m->src.portal_monitor = 0;
}

static void post(Monitor *m, GSourceFunc fn, gpointer data);

static gboolean publishIdle(gpointer data) {
    Monitor *m = (Monitor *)data;
    m->publish_pending = 0;
    if (!m->closed) publishState(m);
    return 0;  // G_SOURCE_REMOVE
}

static void onSignal(GDBusConnection *conn, const char *sender, const char *path,
                     const char *iface, const char *member, GVariant *params, gpointer data) {
    (void)conn; (void)sender; (void)path;
    Monitor *m = (Monitor *)data;
    if (strcmp(iface, LOGIN_MANAGER) == 0) {
        gboolean start = 0;
        if (!gio.variant_is_of_type(params, gio.variant_type_checked("(b)"))) return;
        gio.variant_get(params, "(b)", &start);
        if (strcmp(member, "PrepareForSleep") == 0) onPrepareForSleep(m, start);
        else if (strcmp(member, "PrepareForShutdown") == 0) onPrepareForShutdown(m, start);
    } else if (strcmp(iface, PORTAL_INHIBIT) == 0) {
        if (strcmp(member, "StateChanged") == 0) onPortalState(m, params);
    } else if (strcmp(member, "NameOwnerChanged") == 0) {
        const char *name = NULL, *old_owner = NULL, *new_owner = NULL;
        if (!gio.variant_is_of_type(params, gio.variant_type_checked("(sss)"))) return;
        gio.variant_get(params, "(&s&s&s)", &name, &old_owner, &new_owner);
        onOwnerChanged(m, name, new_owner);
    } else {
        // PropertiesChanged of a watched service. Coalesced: a storm costs one re-read, done once
        // the signals already queued (a PrepareForSleep among them) were dispatched, since idles
        // run below the default priority. Read at once, every notification made a round trip per
        // property and held the sleep / shutdown signals behind it.
        if (!m->publish_pending) {
            m->publish_pending = 1;
            post(m, publishIdle, m);
        }
    }
}

static void subscribe(Monitor *m, GDBusConnection *conn, const char *sender, const char *iface,
                      const char *member, const char *path, const char *arg0) {
    if (!conn || m->sub_count >= (int)(sizeof(m->subs) / sizeof(m->subs[0]))) return;
    m->sub_conns[m->sub_count] = conn;
    m->subs[m->sub_count++] = gio.signal_subscribe(conn, sender, iface, member, path, arg0,
                                                   G_DBUS_SIGNAL_FLAGS_NONE, onSignal, m, NULL);
}

static void subscribeSession(Monitor *m) {
    if (m->session_sub) {
        gio.signal_unsubscribe(m->src.system, m->session_sub);
        m->session_sub = 0;
    }
    if (m->src.session_path[0]) {
        m->session_sub = gio.signal_subscribe(m->src.system, LOGIN_BUS, PROPS_IFACE, "PropertiesChanged",
                                              m->src.session_path, LOGIN_SESSION, G_DBUS_SIGNAL_FLAGS_NONE,
                                              onSignal, m, NULL);
    }
}

static void subscribeAll(Monitor *m) {
    GDBusConnection *sys = m->src.system;
    GDBusConnection *ses = m->src.session;
    subscribe(m, sys, LOGIN_BUS, LOGIN_MANAGER, "PrepareForSleep", LOGIN_PATH, NULL);
    subscribe(m, sys, LOGIN_BUS, LOGIN_MANAGER, "PrepareForShutdown", LOGIN_PATH, NULL);
    subscribe(m, sys, UPOWER_BUS, PROPS_IFACE, "PropertiesChanged", NULL, NULL);
    subscribe(m, sys, PPD_BUS, PROPS_IFACE, "PropertiesChanged", PPD_PATH, NULL);
    subscribe(m, sys, PPD_OLD_BUS, PROPS_IFACE, "PropertiesChanged", PPD_OLD_PATH, NULL);
    subscribe(m, sys, DBUS_BUS, DBUS_BUS, "NameOwnerChanged", DBUS_PATH, LOGIN_BUS);
    subscribe(m, sys, DBUS_BUS, DBUS_BUS, "NameOwnerChanged", DBUS_PATH, UPOWER_BUS);
    subscribe(m, sys, DBUS_BUS, DBUS_BUS, "NameOwnerChanged", DBUS_PATH, PPD_BUS);
    subscribe(m, sys, DBUS_BUS, DBUS_BUS, "NameOwnerChanged", DBUS_PATH, PPD_OLD_BUS);
    subscribe(m, ses, PORTAL_BUS, PROPS_IFACE, "PropertiesChanged", PORTAL_PATH, PORTAL_PROFILE);
    subscribe(m, ses, PORTAL_BUS, PORTAL_INHIBIT, "StateChanged", PORTAL_PATH, NULL);
    subscribe(m, ses, DBUS_BUS, DBUS_BUS, "NameOwnerChanged", DBUS_PATH, PORTAL_BUS);
    subscribeSession(m);
}

static void unsubscribeAll(Monitor *m) {
    for (int i = 0; i < m->sub_count; i++) {
        if (m->subs[i]) gio.signal_unsubscribe(m->sub_conns[i], m->subs[i]);
    }
    m->sub_count = 0;
    if (m->session_sub) gio.signal_unsubscribe(m->src.system, m->session_sub);
    m->session_sub = 0;
}

static gboolean quitLoop(gpointer data) {
    gio.main_loop_quit((GMainLoop *)data);
    return 0;
}

static void *monitorThread(void *arg) {
    Monitor *m = (Monitor *)arg;
    JavaVMAttachArgs args = { JNI_VERSION_1_6, "nucleus-power-monitor", NULL };
    int attached = (*m->jvm)->AttachCurrentThreadAsDaemon(m->jvm, (void **)&m->env, &args) == JNI_OK;

    gio.main_context_push_thread_default(m->context);
    if (attached) {
        m->src.system = bus(G_BUS_TYPE_SYSTEM);
        m->src.session = bus(G_BUS_TYPE_SESSION);
        resolveSession(&m->src);
        // Subscribed before anything is read, so no change in between is lost.
        subscribeAll(m);
        syncInhibitors(m);
        publishState(m);
        startPortalMonitor(m);
    }
    // Run even when the thread could not attach: Kotlin still holds this monitor, and only the
    // quit posted by stop() may free it.
    gio.main_loop_run(m->loop);
    m->closed = 1;
    if (attached) {
        stopPortalMonitor(m);
        unsubscribeAll(m);
        releaseFd(&m->sleep_fd);
        releaseFd(&m->shutdown_fd);
    }
    // Each signal subscription holds a reference on this context until GDBus frees it from an
    // idle dispatched here: without this drain the context (and its wakeup eventfd) outlives the
    // thread, one per generation. Late idles (a setInhibitors after stop) see `closed`.
    while (gio.main_context_iteration(m->context, 0)) {
    }
    if (attached) {
        if (m->src.system) gio.object_unref(m->src.system);
        if (m->src.session) gio.object_unref(m->src.session);
    }
    gio.main_context_pop_thread_default(m->context);
    gio.main_loop_unref(m->loop);
    gio.main_context_unref(m->context);
    if (attached) {
        (*m->env)->DeleteGlobalRef(m->env, m->bridge);
        (*m->jvm)->DetachCurrentThread(m->jvm);
    }
    free(m);
    return NULL;
}

static void post(Monitor *m, GSourceFunc fn, gpointer data) {
    GSource *idle = gio.idle_source_new();
    gio.source_set_callback(idle, fn, data, NULL);
    gio.source_attach(idle, m->context);
    gio.source_unref(idle);
}

JNIEXPORT jboolean JNICALL
Java_dev_nucleusframework_systeminfo_linux_NativeLinuxSystemInfoBridge_nativeStartPowerMonitor(
    JNIEnv *env, jclass clazz, jlong generation, jboolean sandboxed, jstring who) {
    if (current) return JNI_TRUE;
    if (!ensureGio()) return JNI_FALSE;

    Monitor *m = calloc(1, sizeof(Monitor));
    if (!m) return JNI_FALSE;
    (*env)->GetJavaVM(env, &m->jvm);
    m->on_state = (*env)->GetStaticMethodID(env, clazz, "onPowerState", "(J[I)V");
    m->on_event = m->on_state ? (*env)->GetStaticMethodID(env, clazz, "onPowerEvent", "(JIJ)V") : NULL;
    m->on_suspending = m->on_event ? (*env)->GetStaticMethodID(env, clazz, "onPowerSuspending", "(JJ)V") : NULL;
    m->on_shutting_down =
        m->on_suspending ? (*env)->GetStaticMethodID(env, clazz, "onPowerShuttingDown", "(JJ)V") : NULL;
    if (!m->on_shutting_down) {
        nucleus_jni_clear_exception(env);
        free(m);
        return JNI_FALSE;
    }
    m->generation = generation;
    m->src.sandboxed = sandboxed == JNI_TRUE;
    m->src.portal_locked = -1;
    m->sleep_fd = -1;
    m->shutdown_fd = -1;
    m->delay_budget_ms = DELAY_DEFAULT_MS - DELAY_MARGIN_MS;
    snprintf(m->who, sizeof(m->who), "%s", "Nucleus app");
    if (who) {
        const char *chars = (*env)->GetStringUTFChars(env, who, NULL);
        if (chars) {
            if (chars[0]) snprintf(m->who, sizeof(m->who), "%s", chars);
            (*env)->ReleaseStringUTFChars(env, who, chars);
        }
    }
    m->bridge = (*env)->NewGlobalRef(env, clazz);
    // Created here so stop() can always post to it, even before the thread runs.
    m->context = gio.main_context_new();
    m->loop = gio.main_loop_new(m->context, 0);

    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    pthread_t thread;
    int failed = pthread_create(&thread, &attr, monitorThread, m);
    pthread_attr_destroy(&attr);
    if (failed) {
        gio.main_loop_unref(m->loop);
        gio.main_context_unref(m->context);
        (*env)->DeleteGlobalRef(env, m->bridge);
        free(m);
        return JNI_FALSE;
    }
    current = m;
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_dev_nucleusframework_systeminfo_linux_NativeLinuxSystemInfoBridge_nativeStopPowerMonitor(
    JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    Monitor *m = current;
    if (!m) return;
    current = NULL;
    // An idle source on the loop's own context cannot be lost, unlike g_main_loop_quit() racing a
    // g_main_loop_run() that has not started yet. Never joined: the thread frees itself.
    post(m, quitLoop, m->loop);
}

JNIEXPORT void JNICALL
Java_dev_nucleusframework_systeminfo_linux_NativeLinuxSystemInfoBridge_nativeSetPowerInhibitors(
    JNIEnv *env, jclass clazz, jboolean suspend, jboolean shutdown) {
    (void)env; (void)clazz;
    Monitor *m = current;
    if (!m) return;
    atomic_store(&m->want_sleep, suspend == JNI_TRUE);
    atomic_store(&m->want_shutdown, shutdown == JNI_TRUE);
    post(m, syncInhibitorsIdle, m);
}
