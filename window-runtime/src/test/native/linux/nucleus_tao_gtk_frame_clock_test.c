/*
 * Linux, from window-runtime, JDK + GTK 3.24, Wayland and GL development files.
 * Run on an isolated Mutter Wayland display with a 60 Hz virtual monitor:
 *
 * cc -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
 *    src/main/native/linux/nucleus_tao_egl.c src/test/native/linux/nucleus_tao_gtk_frame_clock_test.c \
 *    $(pkg-config --cflags --libs gtk+-3.0 wayland-client egl gl) -ldl -pthread -lm -o /tmp/frame-clock
 * GDK_BACKEND=wayland /tmp/frame-clock
 *
 * For comparison compile the same test with -DBASELINE and the EGL source
 * from 4b859342 (add -I src/main/native/linux for its private header).
 * On Mutter 50.1, the baseline reports zero paints in the last second with
 * complete coverage. With the child registered it reports about 60.
 */
#include <gtk/gtk.h>
#include <gdk/gdkwayland.h>
#include <GL/gl.h>
#include <jni.h>
#include <stdint.h>
#include <stdio.h>

#define JNI(name) Java_dev_nucleusframework_window_tao_ffi_NativeTaoEglBridge_native##name
extern jlong JNI(AttachWayland)(JNIEnv *, jclass, jlong, jlong, jint, jint, jint, jint
#ifndef BASELINE
                               , jlong
#endif
);
extern void JNI(SetOpaqueRegion)(JNIEnv *, jclass, jlong, jint, jint, jint);
extern void JNI(Present)(JNIEnv *, jclass, jlong);
extern void JNI(Detach)(JNIEnv *, jclass, jlong);

static GtkWidget *widget;
static jlong handle;
static int paints, start_paints;
static int leave_bottom_row;

static void painted(GdkFrameClock *clock, gpointer data) {
    (void) clock;
    (void) data;
    paints++;
}

static gboolean attach(gpointer data) {
    (void) data;
    GdkWindow *window = gtk_widget_get_window(widget);
    GdkDisplay *display = gdk_window_get_display(window);
    int w = gdk_window_get_width(window);
    int h = gdk_window_get_height(window);
    int scale = gdk_window_get_scale_factor(window);
    handle = JNI(AttachWayland)(NULL, NULL,
        (jlong) (intptr_t) gdk_wayland_display_get_wl_display(display),
        (jlong) (intptr_t) gdk_wayland_window_get_wl_surface(window),
        w * scale, h * scale, scale, 0
#ifndef BASELINE
        , (jlong) (intptr_t) widget
#endif
    );
    if (!handle) return G_SOURCE_REMOVE;

    /* The bridge normally excludes the bottom row. Ask for one extra row
     * only in this test to simulate a fully opaque child without changing
     * the EGL buffer size. The compositor clips the region to the surface. */
    JNI(SetOpaqueRegion)(NULL, NULL, handle, w, h + !leave_bottom_row, 0);
    glClearColor(0.0, 0.5, 0.0, 1.0);
    glClear(GL_COLOR_BUFFER_BIT);
    JNI(Present)(NULL, NULL, handle);

    /* A single swap is enough. Subsequent frame requests come from GTK. */
    GdkFrameClock *clock = gdk_window_get_frame_clock(window);
    g_signal_connect(clock, "after-paint", G_CALLBACK(painted), NULL);
    gdk_frame_clock_begin_updating(clock);
    gtk_widget_queue_draw(widget);
    return G_SOURCE_REMOVE;
}

static gboolean measure(gpointer data) {
    (void) data;
    start_paints = paints;
    return G_SOURCE_REMOVE;
}

static gboolean finish(gpointer data) {
    (void) data;
    if (handle) {
        gdk_frame_clock_end_updating(gtk_widget_get_frame_clock(widget));
        JNI(Detach)(NULL, NULL, handle);
    }
    gtk_main_quit();
    return G_SOURCE_REMOVE;
}

int main(int argc, char **argv) {
    leave_bottom_row = argc > 1 && g_str_equal(argv[1], "--leave-bottom-row");
    gtk_init(&argc, &argv);
    if (!GDK_IS_WAYLAND_DISPLAY(gdk_display_get_default())) return 2;
    widget = gtk_window_new(GTK_WINDOW_TOPLEVEL);
    gtk_window_set_decorated(GTK_WINDOW(widget), FALSE);
    gtk_window_maximize(GTK_WINDOW(widget));
    gtk_widget_show_all(widget);
    g_timeout_add(600, attach, NULL);
    g_timeout_add(1600, measure, NULL);
    g_timeout_add(2600, finish, NULL);
    gtk_main();
    gtk_widget_destroy(widget);
    printf("paints=%d paints_in_last_second=%d\n", paints, paints - start_paints);
    return !handle || paints == start_paints;
}
