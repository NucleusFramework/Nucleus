/*
 * Where a Linux session's frames go: one RGBA DMA-BUF per session (a GBM buffer on the first
 * usable render node), written by the GPU and imported by window-runtime's TextureView
 * (nucleusDmaBufTextureSource). See docs/internals/media-player.md, "Linux".
 */
#pragma once

#define GST_USE_UNSTABLE_API
#include <gst/gl/gl.h>
#include <gst/video/video.h>
#include <stdint.h>

/** The DMA-BUF a session draws into, as TextureView imports it. */
typedef struct {
    int fd;
    int width;
    int height;
    int stride;
    int fourcc;
    int offset;
    uint64_t modifier;
} VoTexture;

typedef struct VideoOutput VideoOutput;

/**
 * The process's GL display for GStreamer (`gst.gl.GLDisplay`) and the context every pipeline's
 * GL context shares with (`gst.gl.app_context`), or NULL when there is no GPU path (no render
 * node, no EGL, no DMA-BUF import): frames then go through system memory. Not owned (no unref).
 */
GstGLDisplay *vo_gst_display(void);
GstGLContext *vo_gst_app_context(void);

/** A session's output: its own EGL context in the hub's share group. NULL without a GPU path. */
VideoOutput *vo_create(void);

/** Destroys [vo] and its buffers; the caller published a null texture before. Any thread. */
void vo_destroy(VideoOutput *vo);

/**
 * Draws [buffer] (RGBA: a GL texture shared with GStreamer when [isGl], otherwise system memory
 * described by [info]) into the session's DMA-BUF, turned by [matrix] (displayed -> stored,
 * centred normalised coordinates) into a [displayWidth] x [displayHeight] picture, and waits for
 * the GPU (TextureView samples the buffer itself: a whole frame must be there by then).
 *
 * Returns 0 on failure, 1 when drawn into the same buffer, 2 when drawn into a new one, described
 * in [out]: the previous one stays alive until the next reallocation or vo_destroy, so a
 * composition still importing it never reads a closed descriptor. Streaming thread.
 */
int vo_draw(
    VideoOutput *vo,
    GstBuffer *buffer,
    const GstVideoInfo *info,
    gboolean isGl,
    const float matrix[4],
    int displayWidth,
    int displayHeight,
    VoTexture *out);

/** Rendering devices are unusable: a hint for the log, once. */
const char *vo_unavailable_reason(void);
