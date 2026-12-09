/**
 * JNI bridge: GTK clipboard access for the Tao Linux backend (issue #582).
 *
 * Compose Desktop's only clipboard implementation goes through
 * `java.awt.Toolkit.getSystemClipboard()`, which on Linux is X11-only
 * (`sun.awt.X11.XToolkit`). A Tao window is a GTK window on whichever GDK
 * backend the session provides — Wayland by default — so the AWT clipboard
 * ends up reading a *different* selection than the one the window lives on.
 * On KWin the Wayland selection is only published to XWayland while an X11
 * window is active, which makes paste fail in the ordinary case, and with no
 * XWayland at all `getSystemClipboard()` throws `HeadlessException`.
 *
 * GDK is the right layer to fix this at: it speaks the *current* backend
 * (`wl_data_device` with the window's own seat on Wayland, `CLIPBOARD` on
 * X11), needs no `wlr-data-control` (unlike `wl-clipboard` / `arboard`), does
 * not fork a helper process to serve paste requests, and serves the data from
 * this process — the same path every other GTK app takes.
 *
 * The C side is format-agnostic, like the Win32 and NSPasteboard bridges:
 * Kotlin decides which targets a write carries and decodes what a read
 * returns (`TaoLinuxClipboardFormats.kt`). One write publishes every target at
 * once with `gtk_clipboard_set_with_data`, so a copy offers text, HTML, RTF,
 * an image and a file list together, the way browsers and office suites do:
 *
 *   - text     `gtk_target_list_add_text_targets` + `gtk_selection_data_set_text`,
 *              so GTK serves every text alias (UTF8_STRING, STRING, TEXT,
 *              COMPOUND_TEXT, text/plain…) and converts the charset itself.
 *   - others   raw bytes per MIME target (text/html, text/rtf, image/png,
 *              text/uri-list, x-special/gnome-copied-files…), copied into a
 *              payload this file owns until the selection changes hands.
 *
 * Reads: the target list, text (GTK picks the best text target and converts
 * it to UTF-8), the raw bytes of one target, any image re-encoded to PNG by
 * GdkPixbuf (for image targets other than image/png), and `text/uri-list`.
 *
 * Ownership: every write gets a serial, readable from any thread through
 * `nativeOwnedGeneration` while that write still owns the selection and 0 once
 * GTK called its clear function (another client took the selection, or we
 * cleared it). That is the Linux counterpart of the Win32 sequence number and
 * of NSPasteboard's changeCount for `TaoClipboardOwnership`.
 *
 * Reads come in two shapes: an asynchronous one that hands the bytes to a
 * callback (used by the suspending Kotlin API) and a `wait_*` one that spins a
 * nested GTK main loop (used when a `Transferable` is read from a thread that
 * cannot suspend). Every payload crosses as **bytes**, never `jstring`:
 * `GetStringUTFChars` produces modified UTF-8 (CESU-8), which corrupts every
 * non-BMP character (emoji) and truncates embedded NULs.
 *
 * Linked libraries: -ldl. libgtk-3.so.0 / libglib-2.0.so.0 /
 * libgobject-2.0.so.0 / libgdk_pixbuf-2.0.so.0 are dlopen-ed at runtime, like
 * the other helpers in this directory. GDK symbols resolve through the libgtk
 * handle (dlsym searches the handle's dependency chain).
 *
 * Threading: every entry point must run on the GTK main thread (= Tao
 * event-loop thread = Compose's `Dispatchers.Main`).
 */

#include <jni.h>
#include "../jni/nucleus_window_runtime_jni.h"
#include "../../../../../native-common/nucleus_jni.h"
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <dlfcn.h>

/* ── GTK / GDK / GLib types (forward-declared: no dev headers needed) ── */

typedef int           gint;
typedef unsigned int  guint;
typedef int           gboolean;
typedef char          gchar;
typedef unsigned char guchar;
typedef unsigned long gsize;
typedef void          GtkClipboard;     /* opaque */
typedef void          GdkDisplay;       /* opaque */
typedef void          GdkPixbuf;        /* opaque */
typedef void          GdkPixbufLoader;  /* opaque */
typedef void          GtkSelectionData; /* opaque */
typedef void          GError;           /* opaque */
typedef void          GtkTargetList;    /* opaque */
typedef void         *GdkAtom;          /* GdkAtom is a pointer-sized handle in GTK 3 */

/** GtkTargetEntry, GTK 3 ABI. */
typedef struct {
    gchar *target;
    guint flags;
    guint info;
} GtkTargetEntry;

typedef void (*TextReceivedFunc)(GtkClipboard *clipboard, const gchar *text, void *data);
typedef void (*ImageReceivedFunc)(GtkClipboard *clipboard, GdkPixbuf *pixbuf, void *data);
typedef void (*UrisReceivedFunc)(GtkClipboard *clipboard, gchar **uris, void *data);
typedef void (*TargetsReceivedFunc)(GtkClipboard *clipboard, GdkAtom *atoms, gint n_atoms, void *data);
typedef void (*ContentsReceivedFunc)(GtkClipboard *clipboard, GtkSelectionData *selection_data, void *data);
typedef void (*ClipboardGetFunc)(
    GtkClipboard *clipboard, GtkSelectionData *selection_data, guint info, void *user_data);
typedef void (*ClipboardClearFunc)(GtkClipboard *clipboard, void *user_data);

typedef GtkClipboard *(*PFN_gtk_clipboard_get)(GdkAtom selection);
typedef gboolean      (*PFN_gtk_clipboard_set_with_data)(
    GtkClipboard *c, const GtkTargetEntry *targets, guint n_targets,
    ClipboardGetFunc get_func, ClipboardClearFunc clear_func, void *user_data);
typedef void          (*PFN_gtk_clipboard_clear)(GtkClipboard *c);
typedef void          (*PFN_gtk_clipboard_set_can_store)(GtkClipboard *c, const GtkTargetEntry *targets, gint n);
typedef void          (*PFN_gtk_clipboard_request_contents)(
    GtkClipboard *c, GdkAtom target, ContentsReceivedFunc cb, void *data);
typedef GtkSelectionData *(*PFN_gtk_clipboard_wait_for_contents)(GtkClipboard *c, GdkAtom target);
typedef gboolean      (*PFN_gtk_clipboard_wait_for_targets)(GtkClipboard *c, GdkAtom **targets, gint *n_targets);
typedef void          (*PFN_gtk_clipboard_request_text)(GtkClipboard *c, TextReceivedFunc cb, void *data);
typedef void          (*PFN_gtk_clipboard_request_image)(GtkClipboard *c, ImageReceivedFunc cb, void *data);
typedef void          (*PFN_gtk_clipboard_request_uris)(GtkClipboard *c, UrisReceivedFunc cb, void *data);
typedef void          (*PFN_gtk_clipboard_request_targets)(GtkClipboard *c, TargetsReceivedFunc cb, void *data);
typedef gchar        *(*PFN_gtk_clipboard_wait_for_text)(GtkClipboard *c);
typedef GdkPixbuf    *(*PFN_gtk_clipboard_wait_for_image)(GtkClipboard *c);
typedef gchar       **(*PFN_gtk_clipboard_wait_for_uris)(GtkClipboard *c);
typedef void          (*PFN_gtk_selection_data_set)(
    GtkSelectionData *sel, GdkAtom type, gint format, const guchar *data, gint length);
typedef GdkAtom       (*PFN_gtk_selection_data_get_target)(GtkSelectionData *sel);
typedef gboolean      (*PFN_gtk_selection_data_set_text)(GtkSelectionData *sel, const gchar *str, gint len);
typedef const guchar *(*PFN_gtk_selection_data_get_data)(const GtkSelectionData *sel);
typedef gint          (*PFN_gtk_selection_data_get_length)(const GtkSelectionData *sel);
typedef void          (*PFN_gtk_selection_data_free)(GtkSelectionData *sel);
typedef GtkTargetList *(*PFN_gtk_target_list_new)(const GtkTargetEntry *targets, guint ntargets);
typedef void          (*PFN_gtk_target_list_add)(GtkTargetList *list, GdkAtom target, guint flags, guint info);
typedef void          (*PFN_gtk_target_list_add_text_targets)(GtkTargetList *list, guint info);
typedef void          (*PFN_gtk_target_list_unref)(GtkTargetList *list);
typedef GtkTargetEntry *(*PFN_gtk_target_table_new_from_list)(GtkTargetList *list, gint *n_targets);
typedef void          (*PFN_gtk_target_table_free)(GtkTargetEntry *targets, gint n_targets);
typedef GdkAtom       (*PFN_gdk_atom_intern)(const gchar *atom_name, gboolean only_if_exists);
typedef gchar        *(*PFN_gdk_atom_name)(GdkAtom atom);
typedef GdkDisplay   *(*PFN_gdk_display_get_default)(void);
typedef gboolean      (*PFN_gdk_pixbuf_save_to_buffer)(
    GdkPixbuf *pixbuf, gchar **buffer, gsize *size, const char *type, GError **error, ...);
typedef void          (*PFN_g_free)(void *mem);
typedef void          (*PFN_g_strfreev)(gchar **str_array);
typedef void          (*PFN_g_object_unref)(void *object);

static struct {
    int initialized;
    PFN_gtk_clipboard_get                    gtk_clipboard_get;
    PFN_gtk_clipboard_set_with_data          gtk_clipboard_set_with_data;
    PFN_gtk_clipboard_set_can_store          gtk_clipboard_set_can_store; /* optional */
    PFN_gtk_clipboard_clear                  gtk_clipboard_clear;
    PFN_gtk_clipboard_request_contents       gtk_clipboard_request_contents;
    PFN_gtk_clipboard_request_text           gtk_clipboard_request_text;
    PFN_gtk_clipboard_request_image          gtk_clipboard_request_image;
    PFN_gtk_clipboard_request_uris           gtk_clipboard_request_uris;
    PFN_gtk_clipboard_request_targets        gtk_clipboard_request_targets;
    PFN_gtk_clipboard_wait_for_contents      gtk_clipboard_wait_for_contents;
    PFN_gtk_clipboard_wait_for_targets       gtk_clipboard_wait_for_targets;
    PFN_gtk_clipboard_wait_for_text          gtk_clipboard_wait_for_text;
    PFN_gtk_clipboard_wait_for_image         gtk_clipboard_wait_for_image;
    PFN_gtk_clipboard_wait_for_uris          gtk_clipboard_wait_for_uris;
    PFN_gtk_selection_data_set               gtk_selection_data_set;
    PFN_gtk_selection_data_get_target        gtk_selection_data_get_target;
    PFN_gtk_selection_data_set_text          gtk_selection_data_set_text;
    PFN_gtk_selection_data_get_data          gtk_selection_data_get_data;
    PFN_gtk_selection_data_get_length        gtk_selection_data_get_length;
    PFN_gtk_selection_data_free              gtk_selection_data_free;
    PFN_gtk_target_list_new                  gtk_target_list_new;
    PFN_gtk_target_list_add                  gtk_target_list_add;
    PFN_gtk_target_list_add_text_targets     gtk_target_list_add_text_targets;
    PFN_gtk_target_list_unref                gtk_target_list_unref;
    PFN_gtk_target_table_new_from_list       gtk_target_table_new_from_list;
    PFN_gtk_target_table_free                gtk_target_table_free;
    PFN_gdk_atom_intern                      gdk_atom_intern;
    PFN_gdk_atom_name                        gdk_atom_name;
    PFN_gdk_display_get_default              gdk_display_get_default;
    PFN_gdk_pixbuf_save_to_buffer            gdk_pixbuf_save_to_buffer;
    PFN_g_free                               g_free;
    PFN_g_strfreev                           g_strfreev;
    PFN_g_object_unref                       g_object_unref;
} g;

static void *load_first(const char *const *names) {
    for (int i = 0; names[i] != NULL; i++) {
        /* RTLD_LOCAL: keep GTK's closure out of the global symbol scope —
         * on NixOS it pulls libsqlite3, which interposes the sqlite bundled
         * in androidx/Room's JNI lib and segfaults (issue #366). */
        void *h = dlopen(names[i], RTLD_NOW | RTLD_LOCAL);
        if (h != NULL) return h;
    }
    return NULL;
}

static int ensure_gtk_loaded(void) {
    if (g.initialized) return 1;
    const char *gtk_libs[]    = { "libgtk-3.so.0", "libgtk-3.so", NULL };
    const char *glib_libs[]   = { "libglib-2.0.so.0", "libglib-2.0.so", NULL };
    const char *gobject_libs[] = { "libgobject-2.0.so.0", "libgobject-2.0.so", NULL };
    const char *pixbuf_libs[] = { "libgdk_pixbuf-2.0.so.0", "libgdk_pixbuf-2.0.so", NULL };
    void *libgtk     = load_first(gtk_libs);
    void *libglib    = load_first(glib_libs);
    void *libgobject = load_first(gobject_libs);
    void *libpixbuf  = load_first(pixbuf_libs);
    if (libgtk == NULL || libglib == NULL || libgobject == NULL || libpixbuf == NULL) return 0;

#define LOAD(lib, name) g.name = (PFN_##name) dlsym(lib, #name)
    LOAD(libgtk, gtk_clipboard_get);
    LOAD(libgtk, gtk_clipboard_set_with_data);
    LOAD(libgtk, gtk_clipboard_set_can_store);
    LOAD(libgtk, gtk_clipboard_clear);
    LOAD(libgtk, gtk_clipboard_request_contents);
    LOAD(libgtk, gtk_clipboard_request_text);
    LOAD(libgtk, gtk_clipboard_request_image);
    LOAD(libgtk, gtk_clipboard_request_uris);
    LOAD(libgtk, gtk_clipboard_request_targets);
    LOAD(libgtk, gtk_clipboard_wait_for_contents);
    LOAD(libgtk, gtk_clipboard_wait_for_targets);
    LOAD(libgtk, gtk_clipboard_wait_for_text);
    LOAD(libgtk, gtk_clipboard_wait_for_image);
    LOAD(libgtk, gtk_clipboard_wait_for_uris);
    LOAD(libgtk, gtk_selection_data_set);
    LOAD(libgtk, gtk_selection_data_get_target);
    LOAD(libgtk, gtk_selection_data_set_text);
    LOAD(libgtk, gtk_selection_data_get_data);
    LOAD(libgtk, gtk_selection_data_get_length);
    LOAD(libgtk, gtk_selection_data_free);
    LOAD(libgtk, gtk_target_list_new);
    LOAD(libgtk, gtk_target_list_add);
    LOAD(libgtk, gtk_target_list_add_text_targets);
    LOAD(libgtk, gtk_target_list_unref);
    LOAD(libgtk, gtk_target_table_new_from_list);
    LOAD(libgtk, gtk_target_table_free);
    /* gdk_* live in libgdk-3.so.0, which libgtk-3 depends on — dlsym on the
     * libgtk handle searches that dependency chain. */
    LOAD(libgtk, gdk_atom_intern);
    LOAD(libgtk, gdk_atom_name);
    LOAD(libgtk, gdk_display_get_default);
    LOAD(libpixbuf, gdk_pixbuf_save_to_buffer);
    LOAD(libglib, g_free);
    LOAD(libglib, g_strfreev);
    LOAD(libgobject, g_object_unref);
#undef LOAD

    /* gtk_clipboard_set_can_store is optional: without it a clipboard manager
     * just cannot keep our selection after we exit. */
    if (!g.gtk_clipboard_get || !g.gtk_clipboard_set_with_data || !g.gtk_clipboard_clear ||
        !g.gtk_clipboard_request_contents || !g.gtk_clipboard_request_text ||
        !g.gtk_clipboard_request_image || !g.gtk_clipboard_request_uris ||
        !g.gtk_clipboard_request_targets || !g.gtk_clipboard_wait_for_contents ||
        !g.gtk_clipboard_wait_for_targets || !g.gtk_clipboard_wait_for_text ||
        !g.gtk_clipboard_wait_for_image || !g.gtk_clipboard_wait_for_uris ||
        !g.gtk_selection_data_set || !g.gtk_selection_data_get_target ||
        !g.gtk_selection_data_set_text || !g.gtk_selection_data_get_data ||
        !g.gtk_selection_data_get_length || !g.gtk_selection_data_free ||
        !g.gtk_target_list_new || !g.gtk_target_list_add || !g.gtk_target_list_add_text_targets ||
        !g.gtk_target_list_unref || !g.gtk_target_table_new_from_list || !g.gtk_target_table_free ||
        !g.gdk_atom_intern || !g.gdk_atom_name || !g.gdk_display_get_default ||
        !g.gdk_pixbuf_save_to_buffer || !g.g_free || !g.g_strfreev || !g.g_object_unref) {
        return 0;
    }
    g.initialized = 1;
    return 1;
}

/**
 * The `CLIPBOARD` selection of the default display, or NULL when GTK never
 * got initialised (Tao owns `gtk_init`; without a display
 * `gdk_display_get_default` returns NULL and `gtk_clipboard_get` would abort
 * on a GDK assertion).
 */
static GtkClipboard *clipboard_or_null(void) {
    if (!ensure_gtk_loaded()) return NULL;
    if (g.gdk_display_get_default() == NULL) return NULL;
    return g.gtk_clipboard_get(g.gdk_atom_intern("CLIPBOARD", 0 /* only_if_exists */));
}

/* ── JNI plumbing ───────────────────────────────────────────────────── */

static JavaVM *sJVM = NULL;

static void ensure_jvm(JNIEnv *env) {
    if (sJVM == NULL) (*env)->GetJavaVM(env, &sJVM);
}

/**
 * Resolved per call rather than cached: the callback interface has one
 * implementation class per call site, and a jmethodID looked up on one of them
 * must not be used to invoke another. One extra lookup per clipboard read is
 * free next to the round-trip it accompanies.
 */
static jmethodID on_bytes_method(JNIEnv *env, jobject callback) {
    jclass clazz = (*env)->GetObjectClass(env, callback);
    if (clazz == NULL) return NULL;
    jmethodID method = (*env)->GetMethodID(env, clazz, "onBytes", "([B)V");
    (*env)->DeleteLocalRef(env, clazz);
    nucleus_jni_clear_exception(env);
    return method;
}

static JNIEnv *attach_jvm_thread(void) {
    if (sJVM == NULL) return NULL;
    JNIEnv *env = NULL;
    jint status = (*sJVM)->GetEnv(sJVM, (void **)&env, JNI_VERSION_1_8);
    if (status == JNI_EDETACHED) {
        if ((*sJVM)->AttachCurrentThreadAsDaemon(sJVM, (void **)&env, NULL) != JNI_OK) return NULL;
    } else if (status != JNI_OK) {
        return NULL;
    }
    return env;
}

static jbyteArray bytes_to_array(JNIEnv *env, const void *data, size_t len) {
    if (data == NULL) return NULL;
    jbyteArray arr = (*env)->NewByteArray(env, (jsize) len);
    if (arr == NULL) return NULL;
    if (len > 0) (*env)->SetByteArrayRegion(env, arr, 0, (jsize) len, (const jbyte *) data);
    return arr;
}

static jbyteArray string_to_array(JNIEnv *env, const gchar *text) {
    return text == NULL ? NULL : bytes_to_array(env, text, strlen(text));
}

/**
 * Joins a NULL-terminated string vector with '\n' into a freshly malloc-ed
 * buffer. Used for URI lists and target names, which are the only two
 * multi-valued payloads and never contain a newline themselves.
 */
static char *join_lines(gchar **items, size_t *out_len) {
    size_t total = 0;
    int count = 0;
    for (; items != NULL && items[count] != NULL; count++) total += strlen(items[count]) + 1;
    if (count == 0) {
        *out_len = 0;
        char *empty = malloc(1);
        if (empty != NULL) empty[0] = '\0';
        return empty;
    }
    char *buffer = malloc(total);
    if (buffer == NULL) return NULL;
    size_t offset = 0;
    for (int i = 0; i < count; i++) {
        size_t len = strlen(items[i]);
        memcpy(buffer + offset, items[i], len);
        offset += len;
        if (i + 1 < count) buffer[offset++] = '\n';
    }
    *out_len = offset;
    return buffer;
}

/** Invokes the one-shot callback and releases its global ref. */
static void deliver(jobject callback, const void *data, size_t len) {
    if (callback == NULL) return;
    JNIEnv *env = attach_jvm_thread();
    if (env == NULL) return; /* No JVM to release the ref through either. */
    jmethodID method = on_bytes_method(env, callback);
    if (method != NULL) {
        jbyteArray arr = bytes_to_array(env, data, len);
        (*env)->CallVoidMethod(env, callback, method, arr);
        nucleus_jni_clear_exception(env);
        if (arr != NULL) (*env)->DeleteLocalRef(env, arr);
    }
    (*env)->DeleteGlobalRef(env, callback);
}

/* ── Asynchronous receivers ─────────────────────────────────────────── */

static void on_text_received(GtkClipboard *clipboard, const gchar *text, void *data) {
    (void) clipboard;
    deliver((jobject) data, text, text == NULL ? 0 : strlen(text));
}

/**
 * Re-encodes whatever GTK decoded (bmp, tiff, jpeg…) as PNG, so the JVM side
 * has a single format to decode. The pixbuf belongs to GTK for the duration of
 * this callback only.
 */
static void on_image_received(GtkClipboard *clipboard, GdkPixbuf *pixbuf, void *data) {
    (void) clipboard;
    jobject callback = (jobject) data;
    if (pixbuf == NULL) {
        deliver(callback, NULL, 0);
        return;
    }
    gchar *png = NULL;
    gsize png_size = 0;
    if (!g.gdk_pixbuf_save_to_buffer(pixbuf, &png, &png_size, "png", NULL, NULL) || png == NULL) {
        deliver(callback, NULL, 0);
        return;
    }
    deliver(callback, png, (size_t) png_size);
    g.g_free(png);
}

static void on_uris_received(GtkClipboard *clipboard, gchar **uris, void *data) {
    (void) clipboard;
    jobject callback = (jobject) data;
    if (uris == NULL) {
        deliver(callback, NULL, 0);
        return;
    }
    size_t len = 0;
    char *joined = join_lines(uris, &len);
    deliver(callback, joined, len);
    free(joined);
}

static void on_targets_received(GtkClipboard *clipboard, GdkAtom *atoms, gint n_atoms, void *data) {
    (void) clipboard;
    jobject callback = (jobject) data;
    if (atoms == NULL || n_atoms <= 0) {
        deliver(callback, NULL, 0);
        return;
    }
    gchar **names = calloc((size_t) n_atoms + 1, sizeof(gchar *));
    if (names == NULL) {
        deliver(callback, NULL, 0);
        return;
    }
    for (gint i = 0; i < n_atoms; i++) names[i] = g.gdk_atom_name(atoms[i]);
    size_t len = 0;
    char *joined = join_lines(names, &len);
    deliver(callback, joined, len);
    free(joined);
    for (gint i = 0; i < n_atoms; i++) g.g_free(names[i]);
    free(names);
}

/* ── Owned payload ──────────────────────────────────────────────────── */

/** `info` of the text targets; the others use their index in the payload. */
#define TEXT_INFO 0xFFFFu

/**
 * Backing store for `gtk_clipboard_set_with_data`: GTK asks for one target at
 * a time and we answer from here, so the bytes have to outlive the call that
 * published them. Freed by [payload_clear] when the selection changes hands.
 */
typedef struct {
    gchar *text;      /* UTF-8, NUL-terminated; NULL = no text targets */
    gsize text_len;
    int count;
    guchar **data;
    gsize *sizes;
    long long serial;
} payload_t;

/** The payload GTK currently serves from, touched on the GTK thread only. */
static payload_t *current_payload = NULL;
/** Serial of [current_payload] while it owns the selection, else 0; read from any thread. */
static long long owned_serial = 0;
static long long next_serial = 0;

static void payload_free(payload_t *payload) {
    if (payload == NULL) return;
    for (int i = 0; i < payload->count; i++) free(payload->data[i]);
    free(payload->data);
    free(payload->sizes);
    free(payload->text);
    free(payload);
}

static void payload_get(GtkClipboard *clipboard, GtkSelectionData *selection, guint info, void *user_data) {
    (void) clipboard;
    payload_t *payload = (payload_t *) user_data;
    if (payload == NULL) return;
    if (info == TEXT_INFO) {
        /* Converts to whichever text target was asked for (UTF8_STRING,
         * STRING as Latin-1, COMPOUND_TEXT, text/plain;charset=…). */
        if (payload->text != NULL) g.gtk_selection_data_set_text(selection, payload->text, (gint) payload->text_len);
        return;
    }
    if ((int) info >= payload->count) return;
    g.gtk_selection_data_set(
        selection, g.gtk_selection_data_get_target(selection), 8 /* bits per unit */,
        payload->data[info], (gint) payload->sizes[info]);
}

/**
 * GTK's clear function: the selection went to another client, we cleared it,
 * or a newer write of ours replaced it (GTK calls it *before* the new payload
 * is installed, so this payload is still `current_payload` then).
 */
static void payload_clear(GtkClipboard *clipboard, void *user_data) {
    (void) clipboard;
    payload_t *payload = (payload_t *) user_data;
    if (payload == current_payload) {
        current_payload = NULL;
        __atomic_store_n(&owned_serial, 0, __ATOMIC_RELEASE);
    }
    payload_free(payload);
}

/* ── JNI entry points ───────────────────────────────────────────────── */

#define EXPORT JNIEXPORT __attribute__((visibility("default")))

EXPORT jboolean JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoLinuxClipboardBridge_nativeIsAvailable(
    JNIEnv *env, jclass clazz)
{
    (void) env; (void) clazz;
    return clipboard_or_null() != NULL ? JNI_TRUE : JNI_FALSE;
}

/**
 * Takes the selection with every target at once: the text targets when
 * [textUtf8] is not null, then `targets[i]` served as the raw `blobs[i]`.
 * Returns the write's serial (> 0), or 0 when nothing was published (no
 * target at all, out of memory, GTK refused the selection).
 */
EXPORT jlong JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoLinuxClipboardBridge_nativeWrite(
    JNIEnv *env, jclass clazz, jbyteArray textUtf8, jobjectArray targets, jobjectArray blobs)
{
    (void) clazz;
    GtkClipboard *clipboard = clipboard_or_null();
    if (clipboard == NULL || targets == NULL || blobs == NULL) return 0;
    jsize count = (*env)->GetArrayLength(env, targets);
    if (count != (*env)->GetArrayLength(env, blobs)) return 0;
    if (count == 0 && textUtf8 == NULL) return 0;

    payload_t *payload = calloc(1, sizeof(payload_t));
    if (payload == NULL) return 0;
    payload->data = calloc((size_t) (count > 0 ? count : 1), sizeof(guchar *));
    payload->sizes = calloc((size_t) (count > 0 ? count : 1), sizeof(gsize));
    if (payload->data == NULL || payload->sizes == NULL) {
        payload_free(payload);
        return 0;
    }

    GtkTargetList *list = g.gtk_target_list_new(NULL, 0);
    int ok = list != NULL;
    if (ok && textUtf8 != NULL) {
        jsize len = (*env)->GetArrayLength(env, textUtf8);
        payload->text = malloc((size_t) len + 1);
        ok = payload->text != NULL;
        if (ok) {
            (*env)->GetByteArrayRegion(env, textUtf8, 0, len, (jbyte *) payload->text);
            payload->text[len] = '\0';
            payload->text_len = (gsize) len;
            g.gtk_target_list_add_text_targets(list, TEXT_INFO);
        }
    }
    for (jsize i = 0; ok && i < count; i++) {
        jstring target = (jstring) (*env)->GetObjectArrayElement(env, targets, i);
        jbyteArray blob = (jbyteArray) (*env)->GetObjectArrayElement(env, blobs, i);
        if (target == NULL || blob == NULL) {
            ok = 0;
        } else {
            jsize len = (*env)->GetArrayLength(env, blob);
            payload->data[i] = malloc(len > 0 ? (size_t) len : 1);
            const char *name = (*env)->GetStringUTFChars(env, target, NULL); /* MIME names are ASCII */
            if (payload->data[i] == NULL || name == NULL) {
                ok = 0;
            } else {
                (*env)->GetByteArrayRegion(env, blob, 0, len, (jbyte *) payload->data[i]);
                payload->sizes[i] = (gsize) len;
                payload->count = (int) i + 1;
                g.gtk_target_list_add(list, g.gdk_atom_intern(name, 0), 0, (guint) i);
            }
            if (name != NULL) (*env)->ReleaseStringUTFChars(env, target, name);
        }
        if (target != NULL) (*env)->DeleteLocalRef(env, target);
        if (blob != NULL) (*env)->DeleteLocalRef(env, blob);
    }
    if (payload->count < (int) count) ok = 0;
    nucleus_jni_clear_exception(env);

    long long serial = 0;
    if (ok) {
        gint n_entries = 0;
        GtkTargetEntry *entries = g.gtk_target_table_new_from_list(list, &n_entries);
        payload->serial = ++next_serial;
        /* Replacing our own selection runs the previous payload's clear
         * function inside this call, which resets owned_serial first. */
        if (entries != NULL && n_entries > 0 &&
            g.gtk_clipboard_set_with_data(
                clipboard, entries, (guint) n_entries, payload_get, payload_clear, payload)) {
            current_payload = payload;
            serial = payload->serial;
            __atomic_store_n(&owned_serial, serial, __ATOMIC_RELEASE);
            /* Lets a clipboard manager keep every target after we exit. */
            if (g.gtk_clipboard_set_can_store != NULL) g.gtk_clipboard_set_can_store(clipboard, NULL, 0);
            payload = NULL;
        }
        if (entries != NULL) g.gtk_target_table_free(entries, n_entries);
    }
    if (list != NULL) g.gtk_target_list_unref(list);
    payload_free(payload);
    return (jlong) serial;
}

/** The serial of our write while it still owns the selection, else 0. Any thread. */
EXPORT jlong JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoLinuxClipboardBridge_nativeOwnedGeneration(
    JNIEnv *env, jclass clazz)
{
    (void) env; (void) clazz;
    return (jlong) __atomic_load_n(&owned_serial, __ATOMIC_ACQUIRE);
}

/** Drops our ownership of the selection. No-op when another app owns it. */
EXPORT void JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoLinuxClipboardBridge_nativeClear(
    JNIEnv *env, jclass clazz)
{
    (void) env; (void) clazz;
    GtkClipboard *clipboard = clipboard_or_null();
    if (clipboard != NULL && current_payload != NULL) g.gtk_clipboard_clear(clipboard);
}

/* ── Asynchronous reads ─────────────────────────────────────────────── */

static void on_contents_received(GtkClipboard *clipboard, GtkSelectionData *selection, void *data) {
    (void) clipboard;
    jobject callback = (jobject) data;
    gint length = selection == NULL ? -1 : g.gtk_selection_data_get_length(selection);
    const guchar *bytes = length < 0 ? NULL : g.gtk_selection_data_get_data(selection);
    /* A negative length is GTK's "the owner refused or has no such target". */
    deliver(callback, length < 0 ? NULL : (bytes != NULL ? (const void *) bytes : (const void *) ""),
            length < 0 ? 0 : (size_t) length);
}

/**
 * Starts an asynchronous read. Returns JNI_FALSE when the request could not be
 * handed to GTK at all — the callback will never fire in that case and the
 * caller has to resume itself (see `NativeTaoLinuxClipboardBridge`).
 */
static jobject callback_ref_or_null(JNIEnv *env, jobject callback) {
    if (callback == NULL) return NULL;
    ensure_jvm(env);
    if (on_bytes_method(env, callback) == NULL) return NULL;
    return (*env)->NewGlobalRef(env, callback);
}

#define DEFINE_REQUEST(name, gtk_call, receiver)                                          \
    EXPORT jboolean JNICALL                                                               \
    Java_dev_nucleusframework_window_tao_ffi_NativeTaoLinuxClipboardBridge_##name(        \
        JNIEnv *env, jclass clazz, jobject callback)                                      \
    {                                                                                     \
        (void) clazz;                                                                     \
        GtkClipboard *clipboard = clipboard_or_null();                                    \
        if (clipboard == NULL) return JNI_FALSE;                                          \
        jobject global = callback_ref_or_null(env, callback);                             \
        if (global == NULL) return JNI_FALSE;                                             \
        g.gtk_call(clipboard, receiver, global);                                          \
        return JNI_TRUE;                                                                  \
    }

DEFINE_REQUEST(nativeRequestTextUtf8, gtk_clipboard_request_text, on_text_received)
DEFINE_REQUEST(nativeRequestImagePng, gtk_clipboard_request_image, on_image_received)
DEFINE_REQUEST(nativeRequestUriListUtf8, gtk_clipboard_request_uris, on_uris_received)
DEFINE_REQUEST(nativeRequestTargetsUtf8, gtk_clipboard_request_targets, on_targets_received)

/** The raw bytes of one target, e.g. `text/html`, `text/rtf`, `image/png`. */
EXPORT jboolean JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoLinuxClipboardBridge_nativeRequestContents(
    JNIEnv *env, jclass clazz, jstring target, jobject callback)
{
    (void) clazz;
    GtkClipboard *clipboard = clipboard_or_null();
    if (clipboard == NULL || target == NULL) return JNI_FALSE;
    const char *name = (*env)->GetStringUTFChars(env, target, NULL);
    if (name == NULL) return JNI_FALSE;
    GdkAtom atom = g.gdk_atom_intern(name, 0);
    (*env)->ReleaseStringUTFChars(env, target, name);
    jobject global = callback_ref_or_null(env, callback);
    if (global == NULL) return JNI_FALSE;
    g.gtk_clipboard_request_contents(clipboard, atom, on_contents_received, global);
    return JNI_TRUE;
}

/* ── Synchronous reads ──────────────────────────────────────────────── */
/* GTK spins a nested main loop until the owner answers, so these are for
 * callers on the GTK thread that cannot suspend — a `Transferable` read there,
 * the deprecated `ClipboardManager`, foundation's paste enablement. */

EXPORT jbyteArray JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoLinuxClipboardBridge_nativeWaitForTargetsUtf8(
    JNIEnv *env, jclass clazz)
{
    (void) clazz;
    GtkClipboard *clipboard = clipboard_or_null();
    if (clipboard == NULL) return NULL;
    GdkAtom *atoms = NULL;
    gint n_atoms = 0;
    if (!g.gtk_clipboard_wait_for_targets(clipboard, &atoms, &n_atoms) || atoms == NULL || n_atoms <= 0) {
        if (atoms != NULL) g.g_free(atoms);
        return NULL;
    }
    gchar **names = calloc((size_t) n_atoms + 1, sizeof(gchar *));
    jbyteArray arr = NULL;
    if (names != NULL) {
        for (gint i = 0; i < n_atoms; i++) names[i] = g.gdk_atom_name(atoms[i]);
        size_t len = 0;
        char *joined = join_lines(names, &len);
        arr = bytes_to_array(env, joined, len);
        free(joined);
        for (gint i = 0; i < n_atoms; i++) g.g_free(names[i]);
        free(names);
    }
    g.g_free(atoms);
    return arr;
}

EXPORT jbyteArray JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoLinuxClipboardBridge_nativeWaitForTextUtf8(
    JNIEnv *env, jclass clazz)
{
    (void) clazz;
    GtkClipboard *clipboard = clipboard_or_null();
    if (clipboard == NULL) return NULL;
    gchar *text = g.gtk_clipboard_wait_for_text(clipboard);
    if (text == NULL) return NULL;
    jbyteArray arr = string_to_array(env, text);
    g.g_free(text);
    return arr;
}

EXPORT jbyteArray JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoLinuxClipboardBridge_nativeWaitForContents(
    JNIEnv *env, jclass clazz, jstring target)
{
    (void) clazz;
    GtkClipboard *clipboard = clipboard_or_null();
    if (clipboard == NULL || target == NULL) return NULL;
    const char *name = (*env)->GetStringUTFChars(env, target, NULL);
    if (name == NULL) return NULL;
    GdkAtom atom = g.gdk_atom_intern(name, 0);
    (*env)->ReleaseStringUTFChars(env, target, name);
    GtkSelectionData *selection = g.gtk_clipboard_wait_for_contents(clipboard, atom);
    if (selection == NULL) return NULL;
    gint length = g.gtk_selection_data_get_length(selection);
    const guchar *bytes = g.gtk_selection_data_get_data(selection);
    jbyteArray arr = length < 0 ? NULL : bytes_to_array(env, bytes != NULL ? (const void *) bytes : "", (size_t) length);
    g.gtk_selection_data_free(selection);
    return arr;
}

EXPORT jbyteArray JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoLinuxClipboardBridge_nativeWaitForImagePng(
    JNIEnv *env, jclass clazz)
{
    (void) clazz;
    GtkClipboard *clipboard = clipboard_or_null();
    if (clipboard == NULL) return NULL;
    GdkPixbuf *pixbuf = g.gtk_clipboard_wait_for_image(clipboard);
    if (pixbuf == NULL) return NULL;
    gchar *png = NULL;
    gsize png_size = 0;
    jbyteArray arr = NULL;
    if (g.gdk_pixbuf_save_to_buffer(pixbuf, &png, &png_size, "png", NULL, NULL) && png != NULL) {
        arr = bytes_to_array(env, png, (size_t) png_size);
        g.g_free(png);
    }
    /* wait_for_image returns a new reference, unlike the async variant. */
    g.g_object_unref(pixbuf);
    return arr;
}

EXPORT jbyteArray JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoLinuxClipboardBridge_nativeWaitForUriListUtf8(
    JNIEnv *env, jclass clazz)
{
    (void) clazz;
    GtkClipboard *clipboard = clipboard_or_null();
    if (clipboard == NULL) return NULL;
    gchar **uris = g.gtk_clipboard_wait_for_uris(clipboard);
    if (uris == NULL) return NULL;
    size_t len = 0;
    char *joined = join_lines(uris, &len);
    jbyteArray arr = bytes_to_array(env, joined, len);
    free(joined);
    g.g_strfreev(uris);
    return arr;
}
