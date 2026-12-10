/*
 * Linux media engine: GStreamer's playbin3, one pipeline per session, frames drawn by the GPU into
 * a DMA-BUF that window-runtime's TextureView imports (video_output.c). The Linux counterpart of
 * mediaplayer_windows.cpp and nucleus_mediaplayer_macos.m, behind the same JNI shape: sessions are
 * registry ids, the session reports raw events and keeps no player policy (see
 * docs/internals/media-player.md, "Linux").
 *
 * Threads: commands come from the player's serialized context (any JVM thread). Each session has
 * a bus thread, which handles every pipeline message (readiness, seeks landing, end, errors,
 * tracks) and the periodic work (subtitle cues). Frames are drawn on GStreamer's video streaming
 * thread, at their presentation time (appsink syncs on the clock). Every call into the JVM holds
 * the session's callback lock and checks `released`; nRelease sets it under that lock, so nothing
 * reaches the JVM once it returns.
 */
#define GST_USE_UNSTABLE_API
#include <gst/app/gstappsink.h>
#include <gst/audio/audio.h>
#include <gst/gst.h>
#include <gst/pbutils/pbutils.h>
#include <gst/video/video.h>
#include <jni.h>
#include "../jni/nucleus_media_engine_jni.h"
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "audio_effects.h"
#include "buffered_ranges.h"
#include "nucleus_jni.h"
#include "video_output.h"

#define EXPORT __attribute__((visibility("default")))
#define BRIDGE(name) Java_dev_nucleusframework_mediaplayer_linux_LinuxMediaBridge_##name

/* NativeMediaEvents (NativePlaybackSession.kt). */
enum { EV_BUFFERING_ON = 1, EV_BUFFERING_OFF = 2, EV_SEEKED = 3, EV_ENDED = 4, EV_VIDEO_SIZE = 5, EV_LOOPED = 6 };
/* SessionErrorKind. */
enum { KIND_SOURCE = 0, KIND_NETWORK = 1, KIND_CODEC = 2, KIND_UNKNOWN = 3 };
/* GstPlayFlags (playbin3). */
enum {
    PLAY_VIDEO = 1 << 0,
    PLAY_AUDIO = 1 << 1,
    PLAY_TEXT = 1 << 2,
    PLAY_SOFT_VOLUME = 1 << 4,
    PLAY_NATIVE_VIDEO = 1 << 6,
    PLAY_BUFFERING = 1 << 8,
};

#define MAX_VARIANTS 16
/* ID3_SCHEME (TimedMetadata.kt): an ID3 frame carried by an HLS stream. */
#define ID3_SCHEME_URI "id3"

static int g_trace = -1;
#define TRACE(...)                                                  \
    do {                                                            \
        if (g_trace) {                                              \
            fprintf(stderr, "[nucleus_mediaplayer] " __VA_ARGS__); \
            fputc('\n', stderr);                                    \
        }                                                           \
    } while (0)

/* ---- JVM ---- */

static JavaVM *g_vm;
static jclass g_bridge;
static jmethodID g_onReady, g_onEvent, g_onError, g_onTexture, g_onFrame, g_onTracks, g_onCues, g_onMetadata;
static pthread_key_t g_detachKey;

static void detach_thread(void *unused) {
    (void)unused;
    if (g_vm) (*g_vm)->DetachCurrentThread(g_vm);
}

/* The calling thread's env, attaching GStreamer's threads as daemons (detached when they end). */
static JNIEnv *jenv(void) {
    JNIEnv *e = NULL;
    if ((*g_vm)->GetEnv(g_vm, (void **)&e, JNI_VERSION_1_8) == JNI_OK) return e;
    JavaVMAttachArgs args = {JNI_VERSION_1_8, "nucleus-media", NULL};
    if ((*g_vm)->AttachCurrentThreadAsDaemon(g_vm, (void **)&e, &args) != JNI_OK) return NULL;
    pthread_setspecific(g_detachKey, (void *)1);
    return e;
}

static jstring jstr(JNIEnv *e, const char *s) { return s ? (*e)->NewStringUTF(e, s) : NULL; }

/* ---- Sessions ---- */

typedef struct {
    gint64 startMs, endMs;
    char *text;
} Cue;

/* A timed metadata event of the stream (an emsg box's ID3 frame, a DASH EventStream event). */
typedef struct {
    char *scheme, *value, *eventId, *data;
    gint64 startMs, durationMs;
    gboolean delivered;
} TimedEvent;

typedef struct Session {
    gint64 id;
    gint refs;
    GMutex lock;     /* seek queue, selection, cues, ready state */
    GRecMutex cbLock; /* every call into the JVM, and `released` */
    gboolean released;

    GstElement *pipeline;
    GstElement *videoSink; /* appsink */
    GstElement *textSink;  /* appsink */
    GstElement *audioBin;  /* audio-filter: audioconvert ! caps ! [scaletempo] ! fx */
    GstElement *capsFilter, *scaletempo, *fx;
    GstElement *demux; /* the adaptive demuxer, when there is one (weak) */
    GThread *busThread;
    gboolean gl;     /* frames arrive as GL textures shared with us */
    gboolean audioOnly;
    gboolean isFile;
    char *uri;

    /* State, under lock. */
    gboolean ready, errored, missingCodec, live, ended;
    gboolean wantPlaying, bufferingPaused, buffering;
    gboolean looping, closestSync, preservesPitch;
    double rate;
    gint64 durationMs;
    GPtrArray *outbox; /* events for the pipeline, sent once the lock is released (GstEvent*) */
    gboolean seeking, reportSeek;
    guint32 seekSeqnum; /* the seek in flight, matched against the ASYNC_DONE's when it carries it */
    gint seekFlushed;   /* its flush reached a sink: the next ASYNC_DONE is its own (atomic) */
    gint64 seekTarget, pendingSeek;
    gint64 seekStartedUs;

    /* Tracks. */
    GstStreamCollection *collection;
    int audioChoice; /* index among the audio streams, -1 for the default */
    int textChoice;  /* index among the text streams, -1 for none */
    char *selectedIds; /* '\n'-joined ids GStreamer last reported as selected */
    GHashTable *streamLabels; /* stream id -> "language\ttitle" first seen (decoders replace the tags) */
    int variantCount;
    int variantWidth[MAX_VARIANTS], variantHeight[MAX_VARIANTS];
    gint64 variantBitrate[MAX_VARIANTS];
    int variantChoice; /* -1 adaptive */
    char *reportedTracks;

    /* Timed metadata, under lock; delivered when playback crosses them (bus thread). */
    GArray *events; /* TimedEvent */
    gint64 eventsFrom; /* the position the next crossing starts from, -1 to resynchronise */

    /* Cues. */
    GArray *cues; /* Cue */
    char *reportedCues;

    /* Video, written by the streaming thread. */
    VideoOutput *vo;
    gint orientation; /* GstVideoOrientationMethod of the stream's image-orientation tag */
    int displayWidth, displayHeight; /* of the last frame drawn */
    int reportedWidth, reportedHeight;
    gint64 presentedMs; /* start of the frame on screen, rounded up; -1 before the first */
    gint64 rendered, dropped;
    gint64 lastPositionMs;

    AudioEffects effects;
} Session;

static GMutex g_registryLock;
static GHashTable *g_sessions; /* gint64* -> Session* (one reference) */
static gint g_live;

static Session *session_ref(Session *s) {
    g_atomic_int_inc(&s->refs);
    return s;
}

static void session_unref(Session *s) {
    if (!g_atomic_int_dec_and_test(&s->refs)) return;
    if (s->pipeline) gst_object_unref(s->pipeline);
    if (s->videoSink) gst_object_unref(s->videoSink);
    if (s->textSink) gst_object_unref(s->textSink);
    if (s->audioBin) gst_object_unref(s->audioBin);
    if (s->collection) gst_object_unref(s->collection);
    if (s->vo) vo_destroy(s->vo);
    if (s->cues) {
        for (guint i = 0; i < s->cues->len; i++) g_free(g_array_index(s->cues, Cue, i).text);
        g_array_free(s->cues, TRUE);
    }
    if (s->events) {
        for (guint i = 0; i < s->events->len; i++) {
            TimedEvent *t = &g_array_index(s->events, TimedEvent, i);
            g_free(t->scheme);
            g_free(t->value);
            g_free(t->eventId);
            g_free(t->data);
        }
        g_array_free(s->events, TRUE);
    }
    if (s->outbox) g_ptr_array_unref(s->outbox);
    if (s->streamLabels) g_hash_table_unref(s->streamLabels);
    g_free(s->uri);
    g_free(s->selectedIds);
    g_free(s->reportedTracks);
    g_free(s->reportedCues);
    afx_clear(&s->effects);
    g_mutex_clear(&s->lock);
    g_rec_mutex_clear(&s->cbLock);
    free(s);
    g_atomic_int_add(&g_live, -1);
}

/* The session [id] with a reference, or NULL once released. */
static Session *find(jlong id) {
    g_mutex_lock(&g_registryLock);
    Session *s = g_sessions ? g_hash_table_lookup(g_sessions, &id) : NULL;
    if (s) session_ref(s);
    g_mutex_unlock(&g_registryLock);
    return s;
}

#define WITH_SESSION(id, s) \
    Session *s = find(id);  \
    if (!s) return

/* ---- Calls into the JVM (callback lock held, never after release) ---- */

static void cb_event(Session *s, int type, gint64 value) {
    g_rec_mutex_lock(&s->cbLock);
    if (!s->released) {
        TRACE("event %d %" G_GINT64_FORMAT " session=%" G_GINT64_FORMAT, type, value, s->id);
        JNIEnv *e = jenv();
        if (e) {
            (*e)->CallStaticVoidMethod(e, g_bridge, g_onEvent, (jlong)s->id, (jint)type, (jlong)value);
            nucleus_jni_clear_exception(e);
        }
    }
    g_rec_mutex_unlock(&s->cbLock);
}

static void cb_error(Session *s, int kind, const char *message) {
    g_rec_mutex_lock(&s->cbLock);
    if (!s->released) {
        TRACE("error kind=%d %s session=%" G_GINT64_FORMAT, kind, message, s->id);
        JNIEnv *e = jenv();
        if (e) {
            jstring m = jstr(e, message ? message : "");
            (*e)->CallStaticVoidMethod(e, g_bridge, g_onError, (jlong)s->id, (jint)kind, m);
            nucleus_jni_clear_exception(e);
            if (m) (*e)->DeleteLocalRef(e, m);
        }
    }
    g_rec_mutex_unlock(&s->cbLock);
}

static void cb_string(Session *s, jmethodID method, const char *value) {
    g_rec_mutex_lock(&s->cbLock);
    if (!s->released) {
        JNIEnv *e = jenv();
        if (e) {
            jstring v = jstr(e, value);
            (*e)->CallStaticVoidMethod(e, g_bridge, method, (jlong)s->id, v);
            nucleus_jni_clear_exception(e);
            if (v) (*e)->DeleteLocalRef(e, v);
        }
    }
    g_rec_mutex_unlock(&s->cbLock);
}

/* ---- Small helpers ---- */

static gint64 ms_down(GstClockTime t) { return GST_CLOCK_TIME_IS_VALID(t) ? (gint64)(t / GST_MSECOND) : 0; }

/* Rounded up, so the frame containing that millisecond is the frame starting there. */
static gint64 ms_up(GstClockTime t) {
    return GST_CLOCK_TIME_IS_VALID(t) ? (gint64)((t + GST_MSECOND - 1) / GST_MSECOND) : -1;
}

static gint64 now_us(void) { return g_get_monotonic_time(); }

static gboolean has_property(gpointer object, const char *name) {
    return object && g_object_class_find_property(G_OBJECT_GET_CLASS(object), name) != NULL;
}

/* ---- Video frames (streaming thread) ---- */

/* displayed -> stored, centred normalised coordinates, column-major (GLSL mat2). */
static void orientation_matrix(int method, float m[4], gboolean *swaps) {
    static const float k[8][4] = {
        {1, 0, 0, 1},   /* identity */
        {0, -1, 1, 0},  /* rotate-90 (clockwise) */
        {-1, 0, 0, -1}, /* rotate-180 */
        {0, 1, -1, 0},  /* rotate-270 */
        {-1, 0, 0, 1},  /* flip-rotate-0 (horizontal) */
        {1, 0, 0, -1},  /* flip-rotate-180 (vertical) */
        {0, 1, 1, 0},   /* flip-rotate-90 (upper-left / lower-right diagonal) */
        {0, -1, -1, 0}, /* flip-rotate-270 (upper-right / lower-left diagonal) */
    };
    if (method < 0 || method > 7) method = 0;
    memcpy(m, k[method], sizeof(k[0]));
    *swaps = method == 1 || method == 3 || method == 6 || method == 7;
}

static int parse_orientation(const char *tag) {
    if (!tag) return 0;
    static const char *names[8] = {"rotate-0",      "rotate-90",       "rotate-180",     "rotate-270",
                                   "flip-rotate-0", "flip-rotate-180", "flip-rotate-90", "flip-rotate-270"};
    for (int i = 0; i < 8; i++)
        if (!strcmp(tag, names[i])) return i;
    return 0;
}

static void present(Session *s, GstSample *sample) {
    GstBuffer *buffer = gst_sample_get_buffer(sample);
    GstCaps *caps = gst_sample_get_caps(sample);
    GstVideoInfo info;
    if (!buffer || !caps || !gst_video_info_from_caps(&info, caps)) return;
    float matrix[4];
    gboolean swaps = FALSE;
    orientation_matrix(g_atomic_int_get(&s->orientation), matrix, &swaps);
    const int w = swaps ? GST_VIDEO_INFO_HEIGHT(&info) : GST_VIDEO_INFO_WIDTH(&info);
    const int h = swaps ? GST_VIDEO_INFO_WIDTH(&info) : GST_VIDEO_INFO_HEIGHT(&info);

    VoTexture texture;
    const int drawn = s->vo ? vo_draw(s->vo, buffer, &info, s->gl, matrix, w, h, &texture) : 1;
    if (!drawn) return;
    s->displayWidth = w;
    s->displayHeight = h;

    // The start of this frame in the stream's timeline (a seek's segment starts at its target:
    // the frame containing it starts before).
    const GstSegment *segment = gst_sample_get_segment(sample);
    GstClockTime pts = GST_BUFFER_PTS(buffer);
    if (segment && GST_CLOCK_TIME_IS_VALID(pts) && segment->format == GST_FORMAT_TIME) {
        guint64 stream = 0;
        if (gst_segment_to_stream_time_full(segment, GST_FORMAT_TIME, pts, &stream) > 0) {
            s->presentedMs = ms_up(stream);
        } else {
            s->presentedMs = 0;
        }
    }
    s->rendered++;

    g_rec_mutex_lock(&s->cbLock);
    if (!s->released) {
        JNIEnv *e = jenv();
        if (e) {
            if (drawn == 2) {
                TRACE("texture session=%" G_GINT64_FORMAT " fd=%d %dx%d stride=%d modifier=0x%" G_GINT64_MODIFIER "x",
                      s->id, texture.fd, texture.width, texture.height, texture.stride, (gint64)texture.modifier);
                (*e)->CallStaticVoidMethod(e, g_bridge, g_onTexture, (jlong)s->id, (jint)texture.fd,
                                           (jint)texture.width, (jint)texture.height, (jint)texture.stride,
                                           (jint)texture.fourcc, (jint)texture.offset, (jlong)texture.modifier);
                nucleus_jni_clear_exception(e);
            }
            (*e)->CallStaticVoidMethod(e, g_bridge, g_onFrame, (jlong)s->id);
            nucleus_jni_clear_exception(e);
        }
    }
    g_rec_mutex_unlock(&s->cbLock);

    // A new size once the media is ready (an adaptive stream switched variant).
    g_mutex_lock(&s->lock);
    const gboolean resized = s->ready && (w != s->reportedWidth || h != s->reportedHeight);
    if (resized) {
        s->reportedWidth = w;
        s->reportedHeight = h;
    }
    g_mutex_unlock(&s->lock);
    if (resized) {
        cb_event(s, EV_VIDEO_SIZE, ((gint64)w << 32) | (guint32)h);
        // The variant on screen changed: the selected video track with it.
        gst_bus_post(GST_ELEMENT_BUS(s->pipeline),
                     gst_message_new_application(NULL, gst_structure_new_empty("nucleus-tracks")));
    }
}

static GstFlowReturn on_video_preroll(GstAppSink *sink, gpointer data) {
    Session *s = data;
    GstSample *sample = gst_app_sink_pull_preroll(sink);
    if (sample) {
        present(s, sample);
        gst_sample_unref(sample);
    }
    return GST_FLOW_OK;
}

static GstFlowReturn on_video_sample(GstAppSink *sink, gpointer data) {
    Session *s = data;
    GstSample *sample = gst_app_sink_pull_sample(sink);
    if (!sample) return GST_FLOW_FLUSHING;
    present(s, sample);
    gst_sample_unref(sample);
    return GST_FLOW_OK;
}

static GstPadProbeReturn on_video_event(GstPad *pad, GstPadProbeInfo *info, gpointer data) {
    Session *s = data;
    GstEvent *event = GST_PAD_PROBE_INFO_EVENT(info);
    if (GST_EVENT_TYPE(event) == GST_EVENT_TAG) {
        GstTagList *tags = NULL;
        gst_event_parse_tag(event, &tags);
        gchar *orientation = NULL;
        if (tags && gst_tag_list_get_string(tags, GST_TAG_IMAGE_ORIENTATION, &orientation)) {
            g_atomic_int_set(&s->orientation, parse_orientation(orientation));
            g_free(orientation);
        }
    } else if (GST_EVENT_TYPE(event) == GST_EVENT_STREAM_START) {
        g_atomic_int_set(&s->orientation, 0);
    } else if (GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_STOP) {
        g_atomic_int_set(&s->seekFlushed, 1);
    }
    return GST_PAD_PROBE_OK;
}

/* ---- Subtitles (text streaming thread) ---- */

/* The cue as sent to Kotlin: Pango markup behind a U+0002 marker (LinuxCueMarkup parses it into
 * styled cues), or plain UTF-8 as is. The cue, field and span separators of StyledCueCodec are
 * blanked so that no subtitle file can break the encoding; trailing line breaks are dropped. */
static char *cue_text(const char *in, gsize len, gboolean markup) {
    GString *out = g_string_sized_new(len + 1);
    if (markup) g_string_append_c(out, '\002');
    for (gsize i = 0; i < len && in[i]; i++) {
        const char c = in[i];
        g_string_append_c(out, c == '\001' || c == '\002' || c == '\036' || c == '\037' ? ' ' : c);
    }
    while (out->len && (out->str[out->len - 1] == '\n' || out->str[out->len - 1] == '\r')) g_string_truncate(out, out->len - 1);
    return g_string_free(out, FALSE);
}

/* Whether the subtitle stream on [pad] is plain UTF-8 text rather than Pango markup (subparse
 * and most demuxers give markup; Matroska's S_TEXT/UTF8 and some others plain text). */
static gboolean is_plain_utf8(GstPad *pad) {
    GstCaps *caps = gst_pad_get_current_caps(pad);
    if (!caps) return FALSE;
    gboolean plain = FALSE;
    if (gst_caps_get_size(caps) > 0) {
        const GstStructure *st = gst_caps_get_structure(caps, 0);
        const char *format = gst_structure_get_string(st, "format");
        plain = gst_structure_has_name(st, "text/x-raw") && format && !strcmp(format, "utf8");
    }
    gst_caps_unref(caps);
    return plain;
}

/* Pango markup to plain text: tags dropped, the five entities decoded. */
static char *plain_text(const char *in, gsize len) {
    GString *out = g_string_sized_new(len);
    for (gsize i = 0; i < len && in[i]; i++) {
        if (in[i] == '<') {
            while (i < len && in[i] && in[i] != '>') i++;
            continue;
        }
        if (in[i] == '&') {
            static const struct {
                const char *entity;
                char c;
            } entities[] = {{"&amp;", '&'}, {"&lt;", '<'}, {"&gt;", '>'}, {"&quot;", '"'}, {"&apos;", '\''}};
            gboolean matched = FALSE;
            for (size_t k = 0; k < G_N_ELEMENTS(entities); k++) {
                const size_t n = strlen(entities[k].entity);
                if (i + n <= len && !strncmp(in + i, entities[k].entity, n)) {
                    g_string_append_c(out, entities[k].c);
                    i += n - 1;
                    matched = TRUE;
                    break;
                }
            }
            if (matched) continue;
        }
        g_string_append_c(out, in[i]);
    }
    // Trailing line breaks are not part of the cue.
    while (out->len && (out->str[out->len - 1] == '\n' || out->str[out->len - 1] == '\r')) g_string_truncate(out, out->len - 1);
    return g_string_free(out, FALSE);
}

static void store_cue(Session *s, GstBuffer *buffer, const GstSegment *segment, gboolean plainUtf8) {
    if (!buffer || !GST_BUFFER_PTS_IS_VALID(buffer)) return;
    guint64 start = GST_BUFFER_PTS(buffer);
    if (segment && segment->format == GST_FORMAT_TIME) {
        guint64 stream = 0;
        if (gst_segment_to_stream_time_full(segment, GST_FORMAT_TIME, start, &stream) > 0) start = stream;
    }
    const guint64 duration = GST_BUFFER_DURATION_IS_VALID(buffer) ? GST_BUFFER_DURATION(buffer) : 2 * GST_SECOND;
    GstMapInfo map;
    if (!gst_buffer_map(buffer, &map, GST_MAP_READ)) return;
    // A cue whose markup holds no text (only tags or line breaks) is not shown.
    char *visible = plainUtf8 ? NULL : plain_text((const char *)map.data, map.size);
    char *text = cue_text((const char *)map.data, map.size, !plainUtf8);
    gst_buffer_unmap(buffer, &map);
    const gboolean empty = plainUtf8 ? !*text : !*visible;
    g_free(visible);
    if (empty) {
        g_free(text);
        return;
    }
    Cue cue = {ms_down(start), ms_down(start + duration), text};
    g_mutex_lock(&s->lock);
    gboolean known = FALSE;
    for (guint i = 0; i < s->cues->len && !known; i++) {
        const Cue *c = &g_array_index(s->cues, Cue, i);
        known = c->startMs == cue.startMs && !strcmp(c->text, cue.text);
    }
    if (!known && s->textChoice >= 0) {
        g_array_append_val(s->cues, cue);
        TRACE("cue %" G_GINT64_FORMAT "..%" G_GINT64_FORMAT " '%s'", cue.startMs, cue.endMs, cue.text);
    } else {
        g_free(cue.text);
    }
    g_mutex_unlock(&s->lock);
}

/* Each subtitle buffer on its way into the text sink, with the segment it plays in. */
static GstPadProbeReturn on_text(GstPad *pad, GstPadProbeInfo *info, gpointer data) {
    GstEvent *segmentEvent = gst_pad_get_sticky_event(pad, GST_EVENT_SEGMENT, 0);
    const GstSegment *segment = NULL;
    if (segmentEvent) gst_event_parse_segment(segmentEvent, &segment);
    store_cue(data, GST_PAD_PROBE_INFO_BUFFER(info), segment, is_plain_utf8(pad));
    if (segmentEvent) gst_event_unref(segmentEvent);
    return GST_PAD_PROBE_OK;
}

/* ---- Audio effects (audio streaming thread) ---- */

static GstPadProbeReturn on_audio(GstPad *pad, GstPadProbeInfo *info, gpointer data) {
    Session *s = data;
    if (info->type & GST_PAD_PROBE_TYPE_BUFFER) {
        if (!s->effects.active) return GST_PAD_PROBE_OK;
        GstBuffer *buffer = gst_buffer_make_writable(GST_PAD_PROBE_INFO_BUFFER(info));
        GST_PAD_PROBE_INFO_DATA(info) = buffer;
        GstMapInfo map;
        if (gst_buffer_map(buffer, &map, GST_MAP_READWRITE)) {
            afx_process(&s->effects, (float *)map.data, map.size / sizeof(float));
            gst_buffer_unmap(buffer, &map);
        }
    } else if (info->type & (GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM | GST_PAD_PROBE_TYPE_EVENT_FLUSH)) {
        GstEvent *event = GST_PAD_PROBE_INFO_EVENT(info);
        if (GST_EVENT_TYPE(event) == GST_EVENT_CAPS) {
            GstCaps *caps = NULL;
            GstAudioInfo audio;
            gst_event_parse_caps(event, &caps);
            if (caps && gst_audio_info_from_caps(&audio, caps)) {
                afx_set_format(&s->effects, GST_AUDIO_INFO_CHANNELS(&audio), GST_AUDIO_INFO_RATE(&audio));
            }
        } else if (GST_EVENT_TYPE(event) == GST_EVENT_FLUSH_STOP) {
            afx_reset(&s->effects);
            g_atomic_int_set(&s->seekFlushed, 1);
        }
    }
    return GST_PAD_PROBE_OK;
}

/* Inserts or removes scaletempo (pitch kept at rates other than 1) between the caps filter and the
 * effects, from an idle probe so no buffer is in flight. Without it the audio sink resamples. */
static GstPadProbeReturn relink_pitch(GstPad *pad, GstPadProbeInfo *info, gpointer data) {
    Session *s = data;
    GstElement *bin = s->audioBin;
    g_mutex_lock(&s->lock);
    const gboolean want = s->preservesPitch;
    g_mutex_unlock(&s->lock);
    if (want && !s->scaletempo) {
        GstElement *tempo = gst_element_factory_make("scaletempo", NULL);
        if (tempo) {
            gst_bin_add(GST_BIN(bin), tempo);
            gst_element_unlink(s->capsFilter, s->fx);
            gst_element_link_many(s->capsFilter, tempo, s->fx, NULL);
            gst_element_sync_state_with_parent(tempo);
            s->scaletempo = tempo;
        }
    } else if (!want && s->scaletempo) {
        GstElement *tempo = s->scaletempo;
        s->scaletempo = NULL;
        gst_element_unlink_many(s->capsFilter, tempo, s->fx, NULL);
        gst_element_link(s->capsFilter, s->fx);
        gst_element_set_state(tempo, GST_STATE_NULL);
        gst_bin_remove(GST_BIN(bin), tempo);
    }
    return GST_PAD_PROBE_REMOVE;
}

/* ---- Timed metadata ---- */

static gint64 query_position(Session *s);

static void add_event(Session *s, const char *scheme, const char *value, const char *eventId, const char *data,
                      gint64 startMs, gint64 durationMs) {
    g_mutex_lock(&s->lock);
    for (guint i = 0; i < s->events->len; i++) {
        const TimedEvent *t = &g_array_index(s->events, TimedEvent, i);
        if (t->startMs == startMs && !g_strcmp0(t->scheme, scheme) && !g_strcmp0(t->eventId, eventId) &&
            !g_strcmp0(t->data, data)) {
            g_mutex_unlock(&s->lock);
            return;
        }
    }
    TimedEvent t = {g_strdup(scheme), g_strdup(value), g_strdup(eventId), g_strdup(data), startMs, durationMs, FALSE};
    g_array_append_val(s->events, t);
    g_mutex_unlock(&s->lock);
    TRACE("timed metadata %s %s %s '%s' at %" G_GINT64_FORMAT "ms", scheme, value, eventId ? eventId : "-",
          data ? data : "", startMs);
}

static guint32 be32(const guint8 *p) { return ((guint32)p[0] << 24) | ((guint32)p[1] << 16) | ((guint32)p[2] << 8) | p[3]; }

static guint32 syncsafe(const guint8 *p) {
    return ((guint32)(p[0] & 0x7F) << 21) | ((guint32)(p[1] & 0x7F) << 14) | ((guint32)(p[2] & 0x7F) << 7) | (p[3] & 0x7F);
}

/* An ID3 text in its encoding (0 Latin-1, 1 UTF-16 with BOM, 2 UTF-16BE, 3 UTF-8) as UTF-8. */
static char *id3_text(int encoding, const guint8 *p, gsize n) {
    switch (encoding) {
        case 0:
            return g_convert((const char *)p, (gssize)n, "UTF-8", "ISO-8859-1", NULL, NULL, NULL);
        case 1:
            return g_convert((const char *)p, (gssize)n, "UTF-8", "UTF-16", NULL, NULL, NULL);
        case 2:
            return g_convert((const char *)p, (gssize)n, "UTF-8", "UTF-16BE", NULL, NULL, NULL);
        default:
            return g_strndup((const char *)p, n);
    }
}

/* Splits an ID3 text at its first terminator (two bytes wide in UTF-16): [first] and the rest. */
static gsize id3_terminator(int encoding, const guint8 *p, gsize n, gsize *after) {
    const gboolean wide = encoding == 1 || encoding == 2;
    for (gsize i = 0; wide ? i + 1 < n : i < n; i += wide ? 2 : 1) {
        if (p[i] == 0 && (!wide || p[i + 1] == 0)) {
            *after = i + (wide ? 2 : 1);
            return i;
        }
    }
    *after = n;
    return n;
}

/* The text frames of an ID3v2 tag: value = the frame id, id = a TXXX description, data = the text. */
static void parse_id3(Session *s, const char *scheme, const guint8 *p, gsize n, gint64 startMs) {
    if (n < 10 || memcmp(p, "ID3", 3) != 0) return;
    const int version = p[3];
    const gsize size = syncsafe(p + 6);
    gsize at = 10;
    const gsize end = MIN(n, 10 + size);
    while (at + 10 <= end) {
        const guint8 *frame = p + at;
        if (frame[0] == 0) break;
        const gsize length = version >= 4 ? syncsafe(frame + 4) : be32(frame + 4);
        if (length == 0 || at + 10 + length > end) break;
        char frameId[5] = {(char)frame[0], (char)frame[1], (char)frame[2], (char)frame[3], 0};
        const guint8 *body = frame + 10;
        if (frameId[0] == 'T' && length > 1) {
            const int encoding = body[0];
            char *description = NULL, *text = NULL;
            if (!strcmp(frameId, "TXXX")) {
                gsize after = 0;
                const gsize first = id3_terminator(encoding, body + 1, length - 1, &after);
                description = id3_text(encoding, body + 1, first);
                gsize rest = 0;
                const gsize second = id3_terminator(encoding, body + 1 + after, length - 1 - after, &rest);
                text = id3_text(encoding, body + 1 + after, second);
            } else {
                gsize after = 0;
                text = id3_text(encoding, body + 1, id3_terminator(encoding, body + 1, length - 1, &after));
            }
            add_event(s, scheme, frameId, description, text, startMs, 0);
            g_free(description);
            g_free(text);
        }
        at += 10 + length;
    }
}

/* An emsg box (ISO/IEC 23009-1): version 1 carries an absolute presentation time. */
static void parse_emsg(Session *s, const guint8 *p, gsize n) {
    if (n < 4) return;
    const int version = p[0];
    gsize at = 4;
    char *scheme = NULL, *value = NULL;
    guint64 timescale = 0, time = 0, duration = 0, id = 0;
    if (version == 1) {
        if (n < at + 20) return;
        timescale = be32(p + at);
        time = ((guint64)be32(p + at + 4) << 32) | be32(p + at + 8);
        duration = be32(p + at + 12);
        id = be32(p + at + 16);
        at += 20;
        const gsize a = strnlen((const char *)p + at, n - at);
        scheme = g_strndup((const char *)p + at, a);
        at += a + 1;
        const gsize b = at < n ? strnlen((const char *)p + at, n - at) : 0;
        value = g_strndup((const char *)p + at, b);
        at += b + 1;
    } else {
        // Version 0 times are relative to the segment, which this scan does not know.
        return;
    }
    if (timescale > 0 && at <= n) {
        const gint64 startMs = (gint64)(time * 1000 / timescale);
        const guint8 *message = p + at;
        const gsize length = n - at;
        if (length >= 3 && !memcmp(message, "ID3", 3)) {
            parse_id3(s, ID3_SCHEME_URI, message, length, startMs);
        } else {
            char idText[24];
            snprintf(idText, sizeof idText, "%" G_GUINT64_FORMAT, id);
            char *data = g_strndup((const char *)message, length);
            add_event(s, scheme, value, idText, data, startMs, duration == 0xFFFFFFFFu ? 0 : (gint64)(duration * 1000 / timescale));
            g_free(data);
        }
    }
    g_free(scheme);
    g_free(value);
}

/* Top-level boxes of the fMP4 bytes an adaptive demuxer hands its MP4 demuxer: emsg boxes are
 * read, the rest skipped, across buffer boundaries. One per MP4 demuxer. */
typedef struct {
    Session *session;
    guint64 skip;      /* bytes left of the box being skipped */
    GByteArray *box;   /* header, then the whole of an emsg box */
    guint64 boxSize;   /* 0 while the header is incomplete */
} BoxScan;

static void box_scan_reset(BoxScan *scan) {
    scan->skip = 0;
    scan->boxSize = 0;
    g_byte_array_set_size(scan->box, 0);
}

static void box_scan_free(gpointer data) {
    BoxScan *scan = data;
    g_byte_array_unref(scan->box);
    g_free(scan);
}

static void box_scan(BoxScan *scan, const guint8 *p, gsize n) {
    while (n > 0) {
        if (scan->skip > 0) {
            const gsize k = (gsize)MIN((guint64)n, scan->skip);
            scan->skip -= k;
            p += k;
            n -= k;
            continue;
        }
        if (scan->boxSize == 0) {
            const gsize need = 8 - scan->box->len;
            const gsize k = MIN(n, need);
            g_byte_array_append(scan->box, p, (guint)k);
            p += k;
            n -= k;
            if (scan->box->len < 8) return;
            guint64 size = be32(scan->box->data);
            const gboolean emsg = !memcmp(scan->box->data + 4, "emsg", 4);
            if (size < 8) {
                // A 64-bit size or a box to the end: not an emsg, nothing more to read here.
                box_scan_reset(scan);
                scan->skip = G_MAXUINT64;
                return;
            }
            if (emsg && size <= 65536) {
                scan->boxSize = size;
            } else {
                scan->skip = size - 8;
                g_byte_array_set_size(scan->box, 0);
            }
            continue;
        }
        const gsize k = (gsize)MIN((guint64)n, scan->boxSize - scan->box->len);
        g_byte_array_append(scan->box, p, (guint)k);
        p += k;
        n -= k;
        if (scan->box->len == scan->boxSize) {
            parse_emsg(scan->session, scan->box->data + 8, scan->box->len - 8);
            scan->boxSize = 0;
            g_byte_array_set_size(scan->box, 0);
        }
    }
}

static GstPadProbeReturn on_demux_data(GstPad *pad, GstPadProbeInfo *info, gpointer data) {
    BoxScan *scan = data;
    if (info->type & GST_PAD_PROBE_TYPE_BUFFER) {
        GstBuffer *buffer = GST_PAD_PROBE_INFO_BUFFER(info);
        // A new fragment starts on a box boundary.
        if (GST_BUFFER_FLAG_IS_SET(buffer, GST_BUFFER_FLAG_DISCONT)) box_scan_reset(scan);
        GstMapInfo map;
        if (gst_buffer_map(buffer, &map, GST_MAP_READ)) {
            box_scan(scan, map.data, map.size);
            gst_buffer_unmap(buffer, &map);
        }
    } else if (info->type & (GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM | GST_PAD_PROBE_TYPE_EVENT_FLUSH)) {
        const GstEventType type = GST_EVENT_TYPE(GST_PAD_PROBE_INFO_EVENT(info));
        if (type == GST_EVENT_FLUSH_STOP || type == GST_EVENT_STREAM_START || type == GST_EVENT_SEGMENT) {
            box_scan_reset(scan);
        }
    }
    return GST_PAD_PROBE_OK;
}

static void on_demux_pad(GstElement *demux, GstPad *pad, gpointer data) {
    Session *s = data;
    BoxScan *scan = g_new0(BoxScan, 1);
    scan->session = s;
    scan->box = g_byte_array_new();
    gst_pad_add_probe(pad, GST_PAD_PROBE_TYPE_BUFFER | GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM | GST_PAD_PROBE_TYPE_EVENT_FLUSH,
                      on_demux_data, scan,
                      box_scan_free);
}

/* Delivers the events playback crossed since the last tick, once each, in time order. Bus thread. */
static void deliver_events(Session *s) {
    g_mutex_lock(&s->lock);
    if (!s->ready || s->errored || s->events->len == 0) {
        g_mutex_unlock(&s->lock);
        return;
    }
    const gboolean seeking = s->seeking;
    g_mutex_unlock(&s->lock);
    if (seeking) {
        g_mutex_lock(&s->lock);
        s->eventsFrom = -1;
        g_mutex_unlock(&s->lock);
        return;
    }
    GstState state = GST_STATE_NULL;
    gst_element_get_state(s->pipeline, &state, NULL, 0);
    const gint64 position = query_position(s);
    GPtrArray *due = g_ptr_array_new_with_free_func(g_free);
    g_mutex_lock(&s->lock);
    const gint64 from = s->eventsFrom;
    s->eventsFrom = position;
    if (from >= 0 && position < from) {
        // Back to an earlier time (a loop, a seek): the events ahead may come again.
        for (guint i = 0; i < s->events->len; i++) {
            TimedEvent *t = &g_array_index(s->events, TimedEvent, i);
            if (t->startMs > position) t->delivered = FALSE;
        }
    } else if (from >= 0 && state == GST_STATE_PLAYING) {
        for (guint i = 0; i < s->events->len; i++) {
            TimedEvent *t = &g_array_index(s->events, TimedEvent, i);
            if (!t->delivered && t->startMs > from - 1 && t->startMs <= position) {
                t->delivered = TRUE;
                TimedEvent *copy = g_new(TimedEvent, 1);
                *copy = *t;
                g_ptr_array_add(due, copy);
            }
        }
    }
    g_mutex_unlock(&s->lock);
    for (guint i = 0; i < due->len; i++) {
        const TimedEvent *t = g_ptr_array_index(due, i);
        g_rec_mutex_lock(&s->cbLock);
        if (!s->released) {
            JNIEnv *e = jenv();
            if (e) {
                jstring scheme = jstr(e, t->scheme), value = jstr(e, t->value), id = jstr(e, t->eventId),
                        data = jstr(e, t->data);
                (*e)->CallStaticVoidMethod(e, g_bridge, g_onMetadata, (jlong)s->id, scheme, value, id, data,
                                           (jlong)t->startMs, (jlong)t->durationMs);
                nucleus_jni_clear_exception(e);
                if (scheme) (*e)->DeleteLocalRef(e, scheme);
                if (value) (*e)->DeleteLocalRef(e, value);
                if (id) (*e)->DeleteLocalRef(e, id);
                if (data) (*e)->DeleteLocalRef(e, data);
            }
        }
        g_rec_mutex_unlock(&s->cbLock);
    }
    g_ptr_array_unref(due);
}

/* ---- Pipeline ---- */

static GstElement *video_bin(Session *s) {
    GstElement *bin = NULL;
    GError *error = NULL;
    // GPU path: glupload imports whatever the decoder hands out (a DMA-BUF, GL memory, or system
    // memory it uploads), glcolorconvert makes RGBA in GStreamer's context, shared with ours.
    if (vo_gst_display() && gst_element_factory_find("glupload") && gst_element_factory_find("glcolorconvert")) {
        // identity drops the allocation query: glupload would otherwise have a software decoder
        // write into udmabuf memory and import it as a DMA-BUF, which NVIDIA's EGL accepts and
        // samples as zeros (a green picture). Software frames are uploaded as textures instead;
        // hardware decoders (VA-API DMA-BUF, NVDEC GL memory) hand their own memory either way.
        bin = gst_parse_bin_from_description(
            "identity drop-allocation=true ! glupload ! glcolorconvert ! "
            "video/x-raw(memory:GLMemory),format=RGBA,texture-target=2D ! "
            "appsink name=frames",
            TRUE, &error);
        s->gl = bin != NULL;
        g_clear_error(&error);
    }
    if (!bin) {
        bin = gst_parse_bin_from_description("videoconvert ! video/x-raw,format=RGBA ! appsink name=frames", TRUE,
                                             &error);
        g_clear_error(&error);
    }
    if (!bin) return NULL;
    s->videoSink = gst_bin_get_by_name(GST_BIN(bin), "frames");
    g_object_set(s->videoSink, "sync", TRUE, "max-buffers", 2, "drop", FALSE, "enable-last-sample", FALSE, "qos",
                 TRUE, NULL);
    GstAppSinkCallbacks callbacks = {0};
    callbacks.new_preroll = on_video_preroll;
    callbacks.new_sample = on_video_sample;
    // No reference: the pipeline stops (nRelease) before the session can go.
    gst_app_sink_set_callbacks(GST_APP_SINK(s->videoSink), &callbacks, s, NULL);
    GstPad *pad = gst_element_get_static_pad(bin, "sink");
    gst_pad_add_probe(pad, GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM | GST_PAD_PROBE_TYPE_EVENT_FLUSH, on_video_event, s, NULL);
    gst_object_unref(pad);
    return bin;
}

/* Subtitles are read as they arrive (an appsink there stalls playbin3's preroll): the cues are
 * kept with their times, and those containing the position are reported. */
static GstElement *text_sink(Session *s) {
    GstElement *sink = gst_element_factory_make("fakesink", NULL);
    if (!sink) return NULL;
    g_object_set(sink, "sync", FALSE, "async", FALSE, "enable-last-sample", FALSE, NULL);
    GstPad *pad = gst_element_get_static_pad(sink, "sink");
    gst_pad_add_probe(pad, GST_PAD_PROBE_TYPE_BUFFER, on_text, s, NULL);
    gst_object_unref(pad);
    s->textSink = gst_object_ref(sink);
    return sink;
}

static GstElement *audio_bin(Session *s) {
    GstElement *bin = gst_bin_new(NULL);
    GstElement *convert = gst_element_factory_make("audioconvert", NULL);
    GstElement *caps = gst_element_factory_make("capsfilter", NULL);
    GstElement *fx = gst_element_factory_make("identity", NULL);
    if (!convert || !caps || !fx) {
        if (convert) gst_object_unref(convert);
        if (caps) gst_object_unref(caps);
        if (fx) gst_object_unref(fx);
        gst_object_unref(bin);
        return NULL;
    }
    GstCaps *f32 = gst_caps_from_string("audio/x-raw,format=F32LE,layout=interleaved");
    g_object_set(caps, "caps", f32, NULL);
    gst_caps_unref(f32);
    gst_bin_add_many(GST_BIN(bin), convert, caps, fx, NULL);
    s->capsFilter = caps;
    s->fx = fx;
    GstElement *tempo = gst_element_factory_make("scaletempo", NULL);
    if (tempo) {
        gst_bin_add(GST_BIN(bin), tempo);
        gst_element_link_many(convert, caps, tempo, fx, NULL);
        s->scaletempo = tempo;
    } else {
        gst_element_link_many(convert, caps, fx, NULL);
    }
    GstPad *in = gst_element_get_static_pad(convert, "sink");
    GstPad *out = gst_element_get_static_pad(fx, "src");
    gst_element_add_pad(bin, gst_ghost_pad_new("sink", in));
    gst_element_add_pad(bin, gst_ghost_pad_new("src", out));
    gst_object_unref(in);
    gst_object_unref(out);
    GstPad *probe = gst_element_get_static_pad(fx, "sink");
    gst_pad_add_probe(probe, GST_PAD_PROBE_TYPE_BUFFER | GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM | GST_PAD_PROBE_TYPE_EVENT_FLUSH,
                      on_audio, s, NULL);
    gst_object_unref(probe);
    s->audioBin = gst_object_ref(bin);
    return bin;
}

static void on_element_added(GstBin *bin, GstBin *sub, GstElement *element, gpointer data) {
    Session *s = data;
    GstElementFactory *factory = gst_element_get_factory(element);
    const char *name = factory ? gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)) : NULL;
    if (!name) return;
    if (g_str_has_suffix(name, "demux2") || !strcmp(name, "hlsdemux") || !strcmp(name, "dashdemux") ||
        !strcmp(name, "mssdemux")) {
        if (has_property(element, "max-bitrate")) {
            g_mutex_lock(&s->lock);
            s->demux = element; /* lives as long as the pipeline */
            g_mutex_unlock(&s->lock);
        }
    }
    // The fragments' emsg boxes (timed ID3, DASH inband events) are read on their way into the MP4
    // demuxer, which drops them: an adaptive demuxer feeds it (inside hlsdemux2's parsebin, after
    // dashdemux2) in push mode; a plain file is pulled, and a pull is not probed.
    if (!strcmp(name, "qtdemux")) {
        GstPad *pad = gst_element_get_static_pad(element, "sink");
        if (pad) {
            on_demux_pad(element, pad, s);
            gst_object_unref(pad);
        }
    }
    // An HTTP 4xx is final: no retry of a missing playlist or segment.
    if (has_property(element, "max-retries")) g_object_set(element, "max-retries", 0, NULL);
}

static GstBusSyncReply bus_sync(GstBus *bus, GstMessage *message, gpointer data) {
    if (GST_MESSAGE_TYPE(message) != GST_MESSAGE_NEED_CONTEXT) return GST_BUS_PASS;
    const gchar *type = NULL;
    gst_message_parse_context_type(message, &type);
    GstElement *element = GST_ELEMENT(GST_MESSAGE_SRC(message));
    if (!g_strcmp0(type, GST_GL_DISPLAY_CONTEXT_TYPE) && vo_gst_display()) {
        GstContext *context = gst_context_new(GST_GL_DISPLAY_CONTEXT_TYPE, TRUE);
        gst_context_set_gl_display(context, vo_gst_display());
        gst_element_set_context(element, context);
        gst_context_unref(context);
        return GST_BUS_DROP;
    }
    if (!g_strcmp0(type, "gst.gl.app_context") && vo_gst_app_context()) {
        GstContext *context = gst_context_new("gst.gl.app_context", TRUE);
        gst_structure_set(gst_context_writable_structure(context), "context", GST_TYPE_GL_CONTEXT,
                          vo_gst_app_context(), NULL);
        gst_element_set_context(element, context);
        gst_context_unref(context);
        return GST_BUS_DROP;
    }
    return GST_BUS_PASS;
}

/* ---- Seeks (session lock held) ---- */

static void issue_seek_locked(Session *s, gint64 ms) {
    GstSeekFlags flags = GST_SEEK_FLAG_FLUSH;
    flags |= s->closestSync ? (GST_SEEK_FLAG_KEY_UNIT | GST_SEEK_FLAG_SNAP_NEAREST) : GST_SEEK_FLAG_ACCURATE;
    s->seeking = TRUE;
    s->seekTarget = ms;
    s->seekStartedUs = now_us();
    s->ended = FALSE;
    TRACE("seek %" G_GINT64_FORMAT " rate=%g session=%" G_GINT64_FORMAT, ms, s->rate, s->id);
    GstEvent *seek = gst_event_new_seek(s->rate, GST_FORMAT_TIME, flags, GST_SEEK_TYPE_SET, ms * GST_MSECOND,
                                        GST_SEEK_TYPE_NONE, GST_CLOCK_TIME_NONE);
    s->seekSeqnum = gst_event_get_seqnum(seek);
    g_atomic_int_set(&s->seekFlushed, 0);
    g_ptr_array_add(s->outbox, seek);
}

/*
 * Sends the events queued under the lock. Never under it: a flushing seek waits for the
 * streaming threads, which take the lock (a drawn frame, a cue). Never from a streaming thread
 * either (a seek from there deadlocks): JNI calls and the bus thread only.
 */
static void flush_outbox(Session *s) {
    for (;;) {
        g_mutex_lock(&s->lock);
        if (s->outbox->len == 0) {
            g_mutex_unlock(&s->lock);
            return;
        }
        GstEvent *event = g_ptr_array_steal_index(s->outbox, 0);
        g_mutex_unlock(&s->lock);
        const gboolean isSeek = GST_EVENT_TYPE(event) == GST_EVENT_SEEK;
        const guint32 seqnum = gst_event_get_seqnum(event);
        if (gst_element_send_event(s->pipeline, event) || !isSeek) continue;
        // A seek refused: nothing will land. Treated as landed where it was asked.
        TRACE("seek refused");
        g_mutex_lock(&s->lock);
        gboolean report = FALSE;
        gint64 target = 0;
        if (s->seeking && s->seekSeqnum == seqnum && s->pendingSeek < 0) {
            s->seeking = FALSE;
            s->seekStartedUs = 0;
            report = s->reportSeek;
            s->reportSeek = FALSE;
            target = s->seekTarget;
        }
        g_mutex_unlock(&s->lock);
        if (report) cb_event(s, EV_SEEKED, target);
    }
}

/* Releases the lock and sends what was queued under it (JNI calls and the bus thread). */
static void unlock(Session *s) {
    g_mutex_unlock(&s->lock);
    flush_outbox(s);
}

static gint64 query_position(Session *s) {
    gint64 position = 0;
    if (gst_element_query_position(s->pipeline, GST_FORMAT_TIME, &position) && position >= 0) {
        s->lastPositionMs = ms_down((GstClockTime)position);
    }
    return s->lastPositionMs;
}

/* ---- Tracks ---- */

static int stream_count(Session *s, GstStreamType type) {
    int n = 0;
    if (!s->collection) return 0;
    for (guint i = 0; i < gst_stream_collection_get_size(s->collection); i++) {
        if (gst_stream_get_stream_type(gst_stream_collection_get_stream(s->collection, i)) & type) n++;
    }
    return n;
}

/* The [index]th stream of [type] in the collection (not referenced), or NULL. */
static GstStream *stream_at(Session *s, GstStreamType type, int index) {
    if (!s->collection) return NULL;
    int n = 0;
    for (guint i = 0; i < gst_stream_collection_get_size(s->collection); i++) {
        GstStream *stream = gst_stream_collection_get_stream(s->collection, i);
        if (gst_stream_get_stream_type(stream) & type) {
            if (n++ == index) return stream;
        }
    }
    return NULL;
}

/* The default audio stream: the one the stream flags to select, else the first. */
static int default_audio(Session *s) {
    const int n = stream_count(s, GST_STREAM_TYPE_AUDIO);
    for (int i = 0; i < n; i++) {
        if (gst_stream_get_stream_flags(stream_at(s, GST_STREAM_TYPE_AUDIO, i)) & GST_STREAM_FLAG_SELECT) return i;
    }
    return 0;
}

/* Sends the selection: the video (unless audio only), the audio chosen or the default one, and the
 * subtitles chosen, if any. Lock held. */
static void send_selection_locked(Session *s) {
    if (!s->collection) return;
    GList *ids = NULL;
    GstStream *video = s->audioOnly ? NULL : stream_at(s, GST_STREAM_TYPE_VIDEO, 0);
    if (video) ids = g_list_append(ids, (gpointer)gst_stream_get_stream_id(video));
    const int audioIndex = s->audioChoice >= 0 ? s->audioChoice : default_audio(s);
    GstStream *audio = stream_at(s, GST_STREAM_TYPE_AUDIO, audioIndex);
    if (audio) ids = g_list_append(ids, (gpointer)gst_stream_get_stream_id(audio));
    GstStream *text = s->textChoice >= 0 ? stream_at(s, GST_STREAM_TYPE_TEXT, s->textChoice) : NULL;
    if (text) ids = g_list_append(ids, (gpointer)gst_stream_get_stream_id(text));
    // Only when it differs from what GStreamer plays (its default may show subtitles).
    gboolean same = s->selectedIds != NULL;
    for (GList *l = ids; l && same; l = l->next) {
        gchar **selected = g_strsplit(s->selectedIds, "\n", -1);
        gboolean found = FALSE;
        for (int i = 0; selected[i] && !found; i++) found = !strcmp(selected[i], l->data);
        g_strfreev(selected);
        same = found;
    }
    if (same && s->selectedIds) {
        gchar **selected = g_strsplit(s->selectedIds, "\n", -1);
        same = g_strv_length(selected) == g_list_length(ids);
        g_strfreev(selected);
    }
    if (ids && !same) {
        TRACE("select %u streams", g_list_length(ids));
        g_ptr_array_add(s->outbox, gst_event_new_select_streams(ids));
    }
    g_list_free(ids);
}

static gboolean is_selected_locked(Session *s, GstStream *stream) {
    if (!stream || !s->selectedIds) return FALSE;
    const char *id = gst_stream_get_stream_id(stream);
    if (!id) return FALSE;
    gchar **ids = g_strsplit(s->selectedIds, "\n", -1);
    gboolean found = FALSE;
    for (int i = 0; ids[i] && !found; i++) found = !strcmp(ids[i], id);
    g_strfreev(ids);
    return found;
}

static void append_field(GString *out, const char *value) {
    for (const char *p = value ? value : ""; *p; p++) g_string_append_c(out, *p == '\t' || *p == '\n' ? ' ' : *p);
}

static void append_stream(GString *out, Session *s, const char *prefix, int index, GstStream *stream, gboolean selected) {
    gchar *language = NULL, *title = NULL;
    guint bitrate = 0;
    int width = 0, height = 0;
    GstTagList *tags = gst_stream_get_tags(stream);
    if (tags) {
        gst_tag_list_get_string(tags, GST_TAG_LANGUAGE_CODE, &language);
        gst_tag_list_get_string(tags, GST_TAG_TITLE, &title);
        if (!gst_tag_list_get_uint(tags, GST_TAG_BITRATE, &bitrate)) gst_tag_list_get_uint(tags, GST_TAG_NOMINAL_BITRATE, &bitrate);
        gst_tag_list_unref(tags);
    }
    GstCaps *caps = gst_stream_get_caps(stream);
    if (caps && gst_caps_get_size(caps) > 0) {
        const GstStructure *st = gst_caps_get_structure(caps, 0);
        gst_structure_get_int(st, "width", &width);
        gst_structure_get_int(st, "height", &height);
    }
    if (caps) gst_caps_unref(caps);
    // A decoder replaces a stream's tags with its own (bitrate, codec): the language and title the
    // demuxer gave stay those first seen.
    const char *id = gst_stream_get_stream_id(stream);
    if (id) {
        const char *known = g_hash_table_lookup(s->streamLabels, id);
        if (known) {
            gchar **parts = g_strsplit(known, "\t", 2);
            if (!language && parts[0] && *parts[0]) language = g_strdup(parts[0]);
            if (!title && parts[0] && parts[1] && *parts[1]) title = g_strdup(parts[1]);
            g_strfreev(parts);
        } else if (language || title) {
            g_hash_table_insert(s->streamLabels, g_strdup(id),
                                g_strdup_printf("%s\t%s", language ? language : "", title ? title : ""));
        }
    }
    g_string_append_printf(out, "%s%d\t", prefix, index);
    append_field(out, title);
    g_string_append_c(out, '\t');
    append_field(out, language);
    g_string_append_printf(out, "\t%d\t%d\t%u\t%d\n", width, height, bitrate, selected ? 1 : 0);
    g_free(language);
    g_free(title);
}

/* Reports the tracks when they changed. Bus thread. */
static void report_tracks(Session *s) {
    g_mutex_lock(&s->lock);
    if (!s->ready || s->errored) {
        unlock(s);
        return;
    }
    GString *out = g_string_new(NULL);
    if (!s->audioOnly) {
        if (s->variantCount > 0) {
            for (int i = 0; i < s->variantCount; i++) {
                const gboolean selected = s->variantChoice >= 0 ? i == s->variantChoice
                                                                : (s->variantWidth[i] == s->displayWidth &&
                                                                   s->variantHeight[i] == s->displayHeight);
                g_string_append_printf(out, "v:%d\t\t\t%d\t%d\t%" G_GINT64_FORMAT "\t%d\n", i, s->variantWidth[i],
                                       s->variantHeight[i], s->variantBitrate[i], selected ? 1 : 0);
            }
        } else if (s->displayWidth > 0) {
            GstStream *video = stream_at(s, GST_STREAM_TYPE_VIDEO, 0);
            g_string_append_printf(out, "v:0\t\t\t%d\t%d\t0\t1\n", s->displayWidth, s->displayHeight);
            (void)video;
        }
    }
    const int audios = stream_count(s, GST_STREAM_TYPE_AUDIO);
    for (int i = 0; i < audios; i++) {
        GstStream *stream = stream_at(s, GST_STREAM_TYPE_AUDIO, i);
        // A rendition chosen is the one reported: an adaptive demuxer switches to it at its output,
        // once the audio it already buffered at the other one has played.
        const gboolean selected = s->audioChoice >= 0 ? i == s->audioChoice : is_selected_locked(s, stream);
        append_stream(out, s, "a:", i, stream, selected);
    }
    const int texts = stream_count(s, GST_STREAM_TYPE_TEXT);
    for (int i = 0; i < texts; i++) {
        GstStream *stream = stream_at(s, GST_STREAM_TYPE_TEXT, i);
        append_stream(out, s, "t:", i, stream, s->textChoice == i && is_selected_locked(s, stream));
    }
    const gboolean changed = g_strcmp0(out->str, s->reportedTracks) != 0;
    if (changed) {
        g_free(s->reportedTracks);
        s->reportedTracks = g_strdup(out->str);
    }
    unlock(s);
    if (changed) {
        TRACE("tracks\n%s", out->str);
        cb_string(s, g_onTracks, out->str);
    }
    g_string_free(out, TRUE);
}

/* Reports the cues showing at the position when they changed. Bus thread. */
static void report_cues(Session *s) {
    g_mutex_lock(&s->lock);
    if (!s->ready || s->errored) {
        unlock(s);
        return;
    }
    const gint64 at = s->seeking ? s->seekTarget : -1;
    unlock(s);
    gint64 position = at;
    if (position < 0) {
        GstState state = GST_STATE_NULL;
        gst_element_get_state(s->pipeline, &state, NULL, 0);
        position = state == GST_STATE_PLAYING ? query_position(s) : s->presentedMs;
        if (position < 0) position = query_position(s);
    }
    GString *out = g_string_new(NULL);
    g_mutex_lock(&s->lock);
    if (s->textChoice >= 0) {
        for (guint i = 0; i < s->cues->len; i++) {
            const Cue *c = &g_array_index(s->cues, Cue, i);
            if (position >= c->startMs && position < c->endMs) {
                if (out->len) g_string_append_c(out, '\001');
                g_string_append(out, c->text);
            }
        }
    }
    const gboolean changed = g_strcmp0(out->str, s->reportedCues ? s->reportedCues : "") != 0;
    if (changed) {
        g_free(s->reportedCues);
        s->reportedCues = g_strdup(out->str);
    }
    unlock(s);
    if (changed) cb_string(s, g_onCues, out->str);
    g_string_free(out, TRUE);
}

/* ---- Readiness ---- */

static const char *mime_for(const char *uri) {
    static const struct {
        const char *ext, *mime;
    } table[] = {
        {".mp4", "video/mp4"},   {".m4v", "video/mp4"},      {".m4a", "audio/mp4"},
        {".mov", "video/quicktime"}, {".mp3", "audio/mpeg"}, {".flac", "audio/flac"},
        {".wav", "audio/wav"},   {".ogg", "audio/ogg"},      {".opus", "audio/ogg"},
        {".webm", "video/webm"}, {".mkv", "video/x-matroska"}, {".wmv", "video/x-ms-wmv"},
        {".m3u8", "application/vnd.apple.mpegurl"}, {".mpd", "application/dash+xml"},
    };
    if (!uri) return NULL;
    const char *end = uri + strcspn(uri, "?#");
    for (size_t i = 0; i < G_N_ELEMENTS(table); i++) {
        const size_t n = strlen(table[i].ext);
        if ((size_t)(end - uri) > n && !g_ascii_strncasecmp(end - n, table[i].ext, n)) return table[i].mime;
    }
    return NULL;
}

static void report_ready(Session *s) {
    gint64 duration = -1;
    gboolean hasDuration = gst_element_query_duration(s->pipeline, GST_FORMAT_TIME, &duration) && duration > 0;
    // Some parsers (MP3, ADTS) know the duration only once they have read a few frames past the
    // preroll: a source that is not an adaptive stream is never live, so it is waited for (1 s).
    g_mutex_lock(&s->lock);
    const gboolean adaptive = s->demux != NULL;
    unlock(s);
    for (int i = 0; !hasDuration && !adaptive && i < 50; i++) {
        g_usleep(20000);
        hasDuration = gst_element_query_duration(s->pipeline, GST_FORMAT_TIME, &duration) && duration > 0;
    }
    int width = 0, height = 0;
    float fps = 0;
    gboolean hasVideo = FALSE, hasAudio = FALSE;
    int channels = 0, rate = 0;
    if (s->videoSink) {
        GstPad *pad = gst_element_get_static_pad(s->videoSink, "sink");
        GstCaps *caps = gst_pad_get_current_caps(pad);
        GstVideoInfo info;
        if (caps && gst_video_info_from_caps(&info, caps)) {
            hasVideo = TRUE;
            if (GST_VIDEO_INFO_FPS_D(&info) > 0 && GST_VIDEO_INFO_FPS_N(&info) > 0) {
                fps = (float)GST_VIDEO_INFO_FPS_N(&info) / (float)GST_VIDEO_INFO_FPS_D(&info);
            }
            float m[4];
            gboolean swaps = FALSE;
            orientation_matrix(g_atomic_int_get(&s->orientation), m, &swaps);
            width = swaps ? GST_VIDEO_INFO_HEIGHT(&info) : GST_VIDEO_INFO_WIDTH(&info);
            height = swaps ? GST_VIDEO_INFO_WIDTH(&info) : GST_VIDEO_INFO_HEIGHT(&info);
        }
        if (caps) gst_caps_unref(caps);
        gst_object_unref(pad);
    }
    if (s->audioBin) {
        GstPad *pad = gst_element_get_static_pad(s->audioBin, "sink");
        GstCaps *caps = gst_pad_get_current_caps(pad);
        GstAudioInfo info;
        if (caps && gst_audio_info_from_caps(&info, caps)) {
            hasAudio = TRUE;
            channels = GST_AUDIO_INFO_CHANNELS(&info);
            rate = GST_AUDIO_INFO_RATE(&info);
        }
        if (caps) gst_caps_unref(caps);
        gst_object_unref(pad);
    }
    guint64 bitrate = 0;
    g_mutex_lock(&s->lock);
    if (s->collection) {
        for (guint i = 0; i < gst_stream_collection_get_size(s->collection); i++) {
            GstStream *stream = gst_stream_collection_get_stream(s->collection, i);
            if (!is_selected_locked(s, stream)) continue;
            GstTagList *tags = gst_stream_get_tags(stream);
            guint b = 0;
            if (tags && (gst_tag_list_get_uint(tags, GST_TAG_BITRATE, &b) ||
                         gst_tag_list_get_uint(tags, GST_TAG_NOMINAL_BITRATE, &b))) {
                bitrate += b;
            }
            if (tags) gst_tag_list_unref(tags);
        }
    }
    s->ready = TRUE;
    s->durationMs = hasDuration ? ms_down((GstClockTime)duration) : 0;
    s->live = !hasDuration;
    s->reportedWidth = width;
    s->reportedHeight = height;
    unlock(s);
    TRACE("ready session=%" G_GINT64_FORMAT " %" G_GINT64_FORMAT "ms %dx%d fps=%g audio=%dch/%dHz gl=%d",
          s->id, s->durationMs, width, height, fps, channels, rate, s->gl);

    g_rec_mutex_lock(&s->cbLock);
    if (!s->released) {
        JNIEnv *e = jenv();
        if (e) {
            jstring mime = jstr(e, mime_for(s->uri));
            (*e)->CallStaticVoidMethod(e, g_bridge, g_onReady, (jlong)s->id, (jlong)s->durationMs, (jint)width,
                                       (jint)height, (jboolean)hasVideo, (jboolean)hasAudio, mime, (jlong)bitrate,
                                       (jfloat)fps, (jint)channels, (jint)rate);
            nucleus_jni_clear_exception(e);
            if (mime) (*e)->DeleteLocalRef(e, mime);
        }
    }
    g_rec_mutex_unlock(&s->cbLock);
    report_tracks(s);
}

/* ---- Errors ---- */

static gboolean mentions(const char *haystack, const char *needle) {
    return haystack && strcasestr(haystack, needle) != NULL;
}

static gboolean mentions_http_status(const char *text) {
    if (!text) return FALSE;
    for (const char *p = text; (p = strchr(p, '(')) != NULL; p++) {
        if ((p[1] == '4' || p[1] == '5') && g_ascii_isdigit(p[2]) && g_ascii_isdigit(p[3]) && p[4] == ')') return TRUE;
    }
    return mentions(text, "Not Found") || mentions(text, "Forbidden") || mentions(text, "Unauthorized") ||
           mentions(text, "status code") || mentions(text, "HTTP error");
}

/* [fromHttp]: the error comes from an HTTP source element. */
static int classify(Session *s, const GError *error, const char *debug, gboolean fromHttp) {
    const char *message = error ? error->message : NULL;
    if (s->missingCodec) return KIND_CODEC;
    if (!error) return KIND_UNKNOWN;
    // souphttpsrc reports a transport failure (refused, unreachable, reset) as a bare flow error
    // ("Internal data stream error"); an HTTP status is a resource error with the status.
    if (fromHttp && error->domain == GST_STREAM_ERROR && error->code == GST_STREAM_ERROR_FAILED) return KIND_NETWORK;
    if (error->domain == GST_CORE_ERROR && error->code == GST_CORE_ERROR_MISSING_PLUGIN) return KIND_CODEC;
    if (error->domain == GST_STREAM_ERROR) {
        switch (error->code) {
            case GST_STREAM_ERROR_CODEC_NOT_FOUND:
            case GST_STREAM_ERROR_DECODE:
                return KIND_CODEC;
            default:
                return KIND_SOURCE;
        }
    }
    if (error->domain == GST_RESOURCE_ERROR) {
        if (mentions_http_status(message) || mentions_http_status(debug)) return KIND_SOURCE;
        if (mentions(message, "connect") || mentions(debug, "connect") || mentions(debug, "refused") ||
            mentions(debug, "resolve") || mentions(debug, "timed out") || mentions(debug, "network") ||
            mentions(message, "network") || mentions(debug, "Socket I/O")) {
            return KIND_NETWORK;
        }
        return KIND_SOURCE;
    }
    return KIND_UNKNOWN;
}

/* ---- Bus thread ---- */

/* [seqnum]: the ASYNC_DONE's, or 0 to end the seek in flight whatever it is (the watchdog). */
static void handle_async_done(Session *s, guint32 seqnum) {
    g_mutex_lock(&s->lock);
    const gboolean firstTime = !s->ready;
    unlock(s);
    if (firstTime) {
        report_ready(s);
        return;
    }
    g_mutex_lock(&s->lock);
    TRACE("async-done seqnum=%u seek=%u seeking=%d flushed=%d", seqnum, s->seekSeqnum, s->seeking,
          g_atomic_int_get(&s->seekFlushed));
    // A state change (pause) completing while a seek is in flight is not the seek landing: that is
    // the first ASYNC_DONE after the seek's flush reached the sinks (not every element keeps the
    // seek's sequence number on the flush it makes, so the number alone is not enough).
    if (!s->seeking || (seqnum != 0 && seqnum != s->seekSeqnum && !g_atomic_int_get(&s->seekFlushed))) {
        unlock(s);
        return;
    }
    if (s->pendingSeek >= 0) {
        const gint64 next = s->pendingSeek;
        s->pendingSeek = -1;
        issue_seek_locked(s, next);
        unlock(s);
        return;
    }
    s->seeking = FALSE;
    s->seekStartedUs = 0;
    const gboolean report = s->reportSeek;
    s->reportSeek = FALSE;
    const gint64 target = s->seekTarget;
    const gboolean keyFrame = s->closestSync;
    const gboolean play = s->wantPlaying && !s->bufferingPaused;
    unlock(s);
    if (play) gst_element_set_state(s->pipeline, GST_STATE_PLAYING);
    if (report) {
        gint64 landed = target;
        if (keyFrame) {
            landed = s->presentedMs >= 0 ? s->presentedMs : query_position(s);
        }
        cb_event(s, EV_SEEKED, landed);
    }
}

static void handle_eos(Session *s) {
    g_mutex_lock(&s->lock);
    if (s->looping && !s->live) {
        // Native loop: back to the start without leaving PLAYING; the wrap is reported now.
        issue_seek_locked(s, 0);
        unlock(s);
        cb_event(s, EV_LOOPED, 0);
        return;
    }
    s->ended = TRUE;
    unlock(s);
    cb_event(s, EV_ENDED, 0);
}

static void handle_buffering(Session *s, int percent) {
    g_mutex_lock(&s->lock);
    if (!s->ready || s->live || s->errored) {
        unlock(s);
        return;
    }
    if (percent < 100 && !s->buffering) {
        s->buffering = TRUE;
        const gboolean pause = s->wantPlaying;
        s->bufferingPaused = pause;
        unlock(s);
        if (pause) gst_element_set_state(s->pipeline, GST_STATE_PAUSED);
        cb_event(s, EV_BUFFERING_ON, 0);
    } else if (percent >= 100 && s->buffering) {
        s->buffering = FALSE;
        const gboolean resume = s->bufferingPaused && s->wantPlaying && !s->seeking;
        s->bufferingPaused = FALSE;
        unlock(s);
        if (resume) gst_element_set_state(s->pipeline, GST_STATE_PLAYING);
        cb_event(s, EV_BUFFERING_OFF, 0);
    } else {
        unlock(s);
    }
}

static void handle_message(Session *s, GstMessage *message) {
    switch (GST_MESSAGE_TYPE(message)) {
        case GST_MESSAGE_ERROR: {
            GError *error = NULL;
            gchar *debug = NULL;
            gst_message_parse_error(message, &error, &debug);
            TRACE("gst error from %s: %s | %s", GST_OBJECT_NAME(GST_MESSAGE_SRC(message)),
                  error ? error->message : "", debug ? debug : "");
            g_mutex_lock(&s->lock);
            const gboolean first = !s->errored;
            s->errored = TRUE;
            unlock(s);
            if (first) {
                GstElementFactory *factory =
                    GST_IS_ELEMENT(GST_MESSAGE_SRC(message)) ? gst_element_get_factory(GST_ELEMENT(GST_MESSAGE_SRC(message))) : NULL;
                const char *source = factory ? gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)) : "";
                const gboolean fromHttp = strstr(source, "http") != NULL;
                const int kind = classify(s, error, debug, fromHttp);
                gst_element_set_state(s->pipeline, GST_STATE_READY);
                cb_error(s, kind, error ? error->message : "playback failed");
            }
            g_clear_error(&error);
            g_free(debug);
            break;
        }
        case GST_MESSAGE_WARNING: {
            GError *error = NULL;
            gchar *debug = NULL;
            gst_message_parse_warning(message, &error, &debug);
            TRACE("gst warning from %s: %s | %s", GST_OBJECT_NAME(GST_MESSAGE_SRC(message)),
                  error ? error->message : "", debug ? debug : "");
            g_clear_error(&error);
            g_free(debug);
            break;
        }
        case GST_MESSAGE_ELEMENT:
            if (gst_is_missing_plugin_message(message)) {
                g_mutex_lock(&s->lock);
                s->missingCodec = TRUE;
                unlock(s);
            }
            break;
        case GST_MESSAGE_ASYNC_DONE:
            if (GST_MESSAGE_SRC(message) == GST_OBJECT(s->pipeline)) handle_async_done(s, gst_message_get_seqnum(message));
            break;
        case GST_MESSAGE_EOS:
            handle_eos(s);
            break;
        case GST_MESSAGE_BUFFERING: {
            gint percent = 100;
            gst_message_parse_buffering(message, &percent);
            handle_buffering(s, percent);
            break;
        }
        case GST_MESSAGE_QOS:
            if (GST_MESSAGE_SRC(message) == GST_OBJECT(s->videoSink)) {
                GstFormat format;
                guint64 processed = 0, dropped = 0;
                gst_message_parse_qos_stats(message, &format, &processed, &dropped);
                if (format == GST_FORMAT_BUFFERS) s->dropped = (gint64)dropped;
            }
            break;
        case GST_MESSAGE_STREAM_COLLECTION: {
            GstStreamCollection *collection = NULL;
            gst_message_parse_stream_collection(message, &collection);
            g_mutex_lock(&s->lock);
            if (s->collection) gst_object_unref(s->collection);
            s->collection = collection;
            for (guint i = 0; i < gst_stream_collection_get_size(collection); i++) {
                GstStream *stream = gst_stream_collection_get_stream(collection, i);
                const char *id = gst_stream_get_stream_id(stream);
                GstTagList *tags = gst_stream_get_tags(stream);
                gchar *language = NULL, *title = NULL;
                if (tags) {
                    gst_tag_list_get_string(tags, GST_TAG_LANGUAGE_CODE, &language);
                    gst_tag_list_get_string(tags, GST_TAG_TITLE, &title);
                    gst_tag_list_unref(tags);
                }
                if (id && (language || title) && !g_hash_table_contains(s->streamLabels, id)) {
                    g_hash_table_insert(s->streamLabels, g_strdup(id),
                                        g_strdup_printf("%s\t%s", language ? language : "", title ? title : ""));
                }
                g_free(language);
                g_free(title);
            }
            // Nothing selected yet: playbin3 makes its default selection (sending one while the
            // streams are being set up stalls the preroll); STREAMS_SELECTED corrects it.
            unlock(s);
            report_tracks(s);
            break;
        }
        case GST_MESSAGE_STREAMS_SELECTED: {
            GString *ids = g_string_new(NULL);
            const guint n = gst_message_streams_selected_get_size(message);
            for (guint i = 0; i < n; i++) {
                GstStream *stream = gst_message_streams_selected_get_stream(message, i);
                if (ids->len) g_string_append_c(ids, '\n');
                g_string_append(ids, gst_stream_get_stream_id(stream));
                gst_object_unref(stream);
            }
            g_mutex_lock(&s->lock);
            g_free(s->selectedIds);
            s->selectedIds = g_string_free(ids, FALSE);
            send_selection_locked(s);
            unlock(s);
            report_tracks(s);
            break;
        }
        case GST_MESSAGE_APPLICATION: {
            const GstStructure *st = gst_message_get_structure(message);
            if (st && gst_structure_has_name(st, "nucleus-tracks")) report_tracks(s);
            if (st && gst_structure_has_name(st, "nucleus-missing")) {
                g_mutex_lock(&s->lock);
                const gboolean first = !s->errored;
                s->errored = TRUE;
                unlock(s);
                if (first) cb_error(s, KIND_SOURCE, "No such file");
            }
            break;
        }
        default:
            break;
    }
}

static gpointer bus_loop(gpointer data) {
    Session *s = data;
    GstBus *bus = gst_element_get_bus(s->pipeline);
    gint64 nextTick = 0;
    for (;;) {
        g_rec_mutex_lock(&s->cbLock);
        const gboolean released = s->released;
        g_rec_mutex_unlock(&s->cbLock);
        if (released) break;
        GstMessage *message = gst_bus_timed_pop(bus, 40 * GST_MSECOND);
        if (message) {
            handle_message(s, message);
            gst_message_unref(message);
        }
        const gint64 now = now_us();
        if (now >= nextTick) {
            nextTick = now + 40000;
            report_cues(s);
            deliver_events(s);
            // A seek GStreamer never answered (a source that cannot seek) is over after 5 s.
            g_mutex_lock(&s->lock);
            const gboolean stuck = s->seeking && s->seekStartedUs && now - s->seekStartedUs > 5000000;
            unlock(s);
            if (stuck) {
                TRACE("seek never landed");
                handle_async_done(s, 0);
            }
        }
    }
    gst_object_unref(bus);
    session_unref(s);
    return NULL;
}

/* ---- JNI ---- */

EXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_vm = vm;
    JNIEnv *e = NULL;
    if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_8) != JNI_OK) return JNI_ERR;
    jclass local = (*e)->FindClass(e, "dev/nucleusframework/mediaplayer/linux/LinuxMediaBridge");
    if (!local) return JNI_ERR;
    g_bridge = (*e)->NewGlobalRef(e, local);
    (*e)->DeleteLocalRef(e, local);
    g_onReady = (*e)->GetStaticMethodID(e, g_bridge, "onReady", "(JJIIZZLjava/lang/String;JFII)V");
    g_onEvent = (*e)->GetStaticMethodID(e, g_bridge, "onEvent", "(JIJ)V");
    g_onError = (*e)->GetStaticMethodID(e, g_bridge, "onError", "(JILjava/lang/String;)V");
    g_onTexture = (*e)->GetStaticMethodID(e, g_bridge, "onTexture", "(JIIIIIIJ)V");
    g_onFrame = (*e)->GetStaticMethodID(e, g_bridge, "onFrame", "(J)V");
    g_onTracks = (*e)->GetStaticMethodID(e, g_bridge, "onTracks", "(JLjava/lang/String;)V");
    g_onCues = (*e)->GetStaticMethodID(e, g_bridge, "onCues", "(JLjava/lang/String;)V");
    g_onMetadata = (*e)->GetStaticMethodID(
        e, g_bridge, "onTimedMetadata",
        "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;JJ)V");
    if (!g_onReady || !g_onEvent || !g_onError || !g_onTexture || !g_onFrame || !g_onTracks || !g_onCues ||
        !g_onMetadata) {
        return JNI_ERR;
    }
    pthread_key_create(&g_detachKey, detach_thread);
    g_trace = g_strcmp0(g_getenv("NUCLEUS_MEDIA_TRACE"), "1") == 0;
    return JNI_VERSION_1_8;
}

EXPORT jboolean JNICALL BRIDGE(nInit)(JNIEnv *e, jclass cls) {
    GError *error = NULL;
    /* GStreamer's segtrap installs its own SIGSEGV handler around every plugin load (the
     * in-process registry scan, then each lazy load) and exits the process from it. The JVM
     * raises SIGSEGV on purpose (safepoint polls, implicit null checks), so any Java thread
     * reaching a safepoint during a load ended the JVM with exit 255, blaming an innocent
     * plugin (#995). Must precede gst_init; a no-op cost if GStreamer is already initialised. */
    gst_segtrap_set_enabled(FALSE);
    if (!gst_init_check(NULL, NULL, &error)) {
        g_clear_error(&error);
        return JNI_FALSE;
    }
    if (!gst_element_factory_find("playbin3")) return JNI_FALSE;
    g_mutex_lock(&g_registryLock);
    if (!g_sessions) g_sessions = g_hash_table_new_full(g_int64_hash, g_int64_equal, g_free, NULL);
    g_mutex_unlock(&g_registryLock);
    return JNI_TRUE;
}

/** Why frames do not reach the GPU, or null when they do. */
EXPORT jstring JNICALL BRIDGE(nGpuUnavailableReason)(JNIEnv *e, jclass cls) {
    return vo_gst_display() ? NULL : jstr(e, vo_unavailable_reason());
}

EXPORT jboolean JNICALL BRIDGE(nOpen)(JNIEnv *e, jclass cls, jlong id, jstring juri, jboolean audioOnly) {
    const char *chars = (*e)->GetStringUTFChars(e, juri, NULL);
    char *uri = g_strdup(chars);
    (*e)->ReleaseStringUTFChars(e, juri, chars);

    Session *s = calloc(1, sizeof(Session));
    s->id = id;
    s->refs = 1;
    g_mutex_init(&s->lock);
    g_rec_mutex_init(&s->cbLock);
    s->rate = 1.0;
    s->preservesPitch = TRUE;
    s->pendingSeek = -1;
    s->audioChoice = -1;
    s->textChoice = -1;
    s->variantChoice = -1;
    s->presentedMs = -1;
    s->audioOnly = audioOnly;
    s->cues = g_array_new(FALSE, FALSE, sizeof(Cue));
    s->outbox = g_ptr_array_new_with_free_func((GDestroyNotify)gst_event_unref);
    s->streamLabels = g_hash_table_new_full(g_str_hash, g_str_equal, g_free, g_free);
    s->events = g_array_new(FALSE, FALSE, sizeof(TimedEvent));
    s->eventsFrom = -1;
    afx_init(&s->effects);
    g_atomic_int_inc(&g_live);

    // A path is a file; anything with a scheme is a URI.
    gboolean missing = FALSE;
    if (uri[0] == '/') {
        s->isFile = TRUE;
        missing = !g_file_test(uri, G_FILE_TEST_IS_REGULAR);
        GError *error = NULL;
        s->uri = g_filename_to_uri(uri, NULL, &error);
        g_clear_error(&error);
        if (!s->uri) s->uri = g_strconcat("file://", uri, NULL);
    } else {
        s->isFile = g_str_has_prefix(uri, "file:");
        s->uri = g_strdup(uri);
    }
    g_free(uri);

    s->pipeline = gst_element_factory_make("playbin3", NULL);
    if (!s->pipeline) {
        session_unref(s);
        return JNI_FALSE;
    }
    gst_object_ref_sink(s->pipeline);
    guint flags = PLAY_AUDIO | PLAY_SOFT_VOLUME | PLAY_BUFFERING;
    if (!s->audioOnly) {
        flags |= PLAY_VIDEO | PLAY_TEXT | PLAY_NATIVE_VIDEO;
        s->vo = vo_create();
        GstElement *video = video_bin(s);
        if (video) g_object_set(s->pipeline, "video-sink", video, NULL);
        GstElement *text = text_sink(s);
        if (text) g_object_set(s->pipeline, "text-sink", text, NULL);
    }
    g_object_set(s->pipeline, "flags", flags, NULL);
    GstElement *audio = audio_bin(s);
    if (audio) g_object_set(s->pipeline, "audio-filter", audio, NULL);
    g_object_set(s->pipeline, "uri", s->uri, NULL);
    g_signal_connect(s->pipeline, "deep-element-added", G_CALLBACK(on_element_added), s);

    GstBus *bus = gst_element_get_bus(s->pipeline);
    gst_bus_set_sync_handler(bus, bus_sync, NULL, NULL);
    gst_object_unref(bus);

    g_mutex_lock(&g_registryLock);
    gint64 *key = g_new(gint64, 1);
    *key = id;
    g_hash_table_insert(g_sessions, key, s);
    g_mutex_unlock(&g_registryLock);

    TRACE("open session=%" G_GINT64_FORMAT " %s audioOnly=%d gpu=%s", s->id, s->uri, s->audioOnly,
          s->vo ? (s->gl ? "gl" : "upload") : "none");
    s->busThread = g_thread_new("nucleus-media-bus", bus_loop, session_ref(s));
    if (missing) {
        // Checked first: GStreamer's message for a missing file says no more than that.
        gst_bus_post(GST_ELEMENT_BUS(s->pipeline),
                     gst_message_new_application(NULL, gst_structure_new_empty("nucleus-missing")));
    } else {
        gst_element_set_state(s->pipeline, GST_STATE_PAUSED);
    }
    return JNI_TRUE;
}

EXPORT void JNICALL BRIDGE(nPlay)(JNIEnv *e, jclass cls, jlong id) {
    WITH_SESSION(id, s);
    g_mutex_lock(&s->lock);
    s->wantPlaying = TRUE;
    const gboolean go = s->ready && !s->errored && !s->bufferingPaused;
    unlock(s);
    if (go) gst_element_set_state(s->pipeline, GST_STATE_PLAYING);
    session_unref(s);
}

EXPORT void JNICALL BRIDGE(nPause)(JNIEnv *e, jclass cls, jlong id) {
    WITH_SESSION(id, s);
    g_mutex_lock(&s->lock);
    s->wantPlaying = FALSE;
    s->bufferingPaused = FALSE;
    const gboolean go = s->ready && !s->errored;
    unlock(s);
    if (go) gst_element_set_state(s->pipeline, GST_STATE_PAUSED);
    session_unref(s);
}

EXPORT void JNICALL BRIDGE(nSeek)(JNIEnv *e, jclass cls, jlong id, jlong positionMs) {
    WITH_SESSION(id, s);
    g_mutex_lock(&s->lock);
    if (s->ready && !s->errored) {
        s->reportSeek = TRUE;
        if (s->seeking) {
            // GStreamer would take it, but answer the burst with one ASYNC_DONE for whichever it
            // finished: only the latest waits, issued once the current one landed.
            s->pendingSeek = positionMs;
            s->seekTarget = positionMs;
        } else {
            issue_seek_locked(s, positionMs);
        }
    }
    unlock(s);
    session_unref(s);
}

EXPORT void JNICALL BRIDGE(nSetVolume)(JNIEnv *e, jclass cls, jlong id, jfloat volume) {
    WITH_SESSION(id, s);
    g_object_set(s->pipeline, "volume", (gdouble)volume, NULL);
    session_unref(s);
}

EXPORT void JNICALL BRIDGE(nSetRate)(JNIEnv *e, jclass cls, jlong id, jfloat rate) {
    WITH_SESSION(id, s);
    g_mutex_lock(&s->lock);
    if (rate > 0 && rate != s->rate) {
        s->rate = rate;
        // A rate is a segment property: a seek to where playback is carries it (the next seek of a
        // burst does already).
        if (s->ready && !s->errored && !s->live) {
            if (s->seeking) {
                if (s->pendingSeek < 0) s->pendingSeek = s->seekTarget;
            } else {
                unlock(s);
                const gint64 at = s->ended ? s->durationMs : query_position(s);
                g_mutex_lock(&s->lock);
                if (!s->seeking) issue_seek_locked(s, at);
            }
        }
    }
    unlock(s);
    session_unref(s);
}

EXPORT void JNICALL BRIDGE(nSetLooping)(JNIEnv *e, jclass cls, jlong id, jboolean looping) {
    WITH_SESSION(id, s);
    g_mutex_lock(&s->lock);
    s->looping = looping;
    unlock(s);
    session_unref(s);
}

EXPORT void JNICALL BRIDGE(nSetSeekMode)(JNIEnv *e, jclass cls, jlong id, jboolean closestSync) {
    WITH_SESSION(id, s);
    g_mutex_lock(&s->lock);
    s->closestSync = closestSync;
    unlock(s);
    session_unref(s);
}

EXPORT void JNICALL BRIDGE(nSetPreservesPitch)(JNIEnv *e, jclass cls, jlong id, jboolean preserves) {
    WITH_SESSION(id, s);
    g_mutex_lock(&s->lock);
    const gboolean changed = s->preservesPitch != (gboolean)preserves;
    s->preservesPitch = preserves;
    unlock(s);
    if (changed && s->audioBin && s->capsFilter) {
        GstPad *pad = gst_element_get_static_pad(s->capsFilter, "src");
        gst_pad_add_probe(pad, GST_PAD_PROBE_TYPE_IDLE, relink_pitch, s, NULL);
        gst_object_unref(pad);
    }
    session_unref(s);
}

EXPORT void JNICALL BRIDGE(nSetAudioEffects)(JNIEnv *e, jclass cls, jlong id, jfloat gainDb, jfloatArray jhz,
                                              jfloatArray jdb) {
    WITH_SESSION(id, s);
    const jsize n = (*e)->GetArrayLength(e, jhz);
    jfloat *hz = (*e)->GetFloatArrayElements(e, jhz, NULL);
    jfloat *db = (*e)->GetFloatArrayElements(e, jdb, NULL);
    afx_set(&s->effects, gainDb, hz, db, n);
    (*e)->ReleaseFloatArrayElements(e, jhz, hz, JNI_ABORT);
    (*e)->ReleaseFloatArrayElements(e, jdb, db, JNI_ABORT);
    session_unref(s);
}

EXPORT jfloat JNICALL BRIDGE(nOutputLevel)(JNIEnv *e, jclass cls, jlong id) {
    Session *s = find(id);
    if (!s) return NAN;
    const float level = s->effects.active ? afx_level_db(&s->effects) : NAN;
    session_unref(s);
    return level;
}

// GStreamer can answer a buffering query in a different unit than the one requested.
static jdoubleArray read_buffered_ranges(JNIEnv *e, Session *s, GstFormat request, gint64 durationMs) {
    GstQuery *query = gst_query_new_buffering(request);
    jdoubleArray out = NULL;
    if (gst_element_query(s->pipeline, query)) {
        GArray *pairs = buffered_ranges_from_query(query, durationMs);
        if (pairs) {
            out = (*e)->NewDoubleArray(e, (jsize)pairs->len);
            if (out && pairs->len) (*e)->SetDoubleArrayRegion(e, out, 0, (jsize)pairs->len, (jdouble *)pairs->data);
            g_array_free(pairs, TRUE);
        }
    }
    gst_query_unref(query);
    return out;
}

EXPORT jdoubleArray JNICALL BRIDGE(nBufferedRanges)(JNIEnv *e, jclass cls, jlong id) {
    Session *s = find(id);
    if (!s) return NULL;
    g_mutex_lock(&s->lock);
    const gint64 durationMs = s->durationMs;
    g_mutex_unlock(&s->lock);
    jdoubleArray out;
    if (s->isFile && durationMs > 0) {
        const jdouble pair[] = {0.0, durationMs / 1000.0};
        out = (*e)->NewDoubleArray(e, 2);
        if (out) (*e)->SetDoubleArrayRegion(e, out, 0, 2, pair);
    } else {
        out = read_buffered_ranges(e, s, GST_FORMAT_TIME, durationMs);
        if (!out && durationMs > 0 && !(*e)->ExceptionCheck(e))
            out = read_buffered_ranges(e, s, GST_FORMAT_PERCENT, durationMs);
    }
    session_unref(s);
    return out;
}

EXPORT jlongArray JNICALL BRIDGE(nStats)(JNIEnv *e, jclass cls, jlong id) {
    Session *s = find(id);
    if (!s) return NULL;
    gint64 ahead = 0;
    const gint64 position = query_position(s);
    GstQuery *query = gst_query_new_buffering(GST_FORMAT_TIME);
    if (gst_element_query(s->pipeline, query)) {
        const guint ranges = gst_query_get_n_buffering_ranges(query);
        for (guint i = 0; i < ranges; i++) {
            gint64 start = 0, stop = 0;
            gst_query_parse_nth_buffering_range(query, i, &start, &stop);
            if (start <= position * GST_MSECOND && stop >= position * GST_MSECOND) {
                ahead = ms_down((GstClockTime)stop) - position;
            }
        }
        if (ahead <= 0) {
            gint64 left = 0;
            gst_query_parse_buffering_range(query, NULL, NULL, NULL, &left);
            if (left > 0) ahead = left;
        }
    }
    gst_query_unref(query);
    // A local file is all there: what remains of it is ahead.
    if (ahead <= 0 && s->isFile && s->durationMs > position) ahead = s->durationMs - position;
    jlong values[3] = {s->rendered, s->dropped, ahead};
    jlongArray out = (*e)->NewLongArray(e, 3);
    if (out) (*e)->SetLongArrayRegion(e, out, 0, 3, values);
    session_unref(s);
    return out;
}

static void seekable(Session *s, gint64 *start, gint64 *end) {
    *start = *end = -1;
    GstQuery *query = gst_query_new_seeking(GST_FORMAT_TIME);
    if (gst_element_query(s->pipeline, query)) {
        gboolean ok = FALSE;
        gint64 a = -1, b = -1;
        gst_query_parse_seeking(query, NULL, &ok, &a, &b);
        if (ok && a >= 0 && b > a) {
            *start = ms_down((GstClockTime)a);
            *end = ms_down((GstClockTime)b);
        }
    }
    gst_query_unref(query);
    // A live HLS stream's seekable range stops a few target durations before the live edge, yet
    // what is already loaded past it plays and seeks exactly: the window runs to the loaded end
    // (as AVPlayer's on macOS).
    g_mutex_lock(&s->lock);
    GstElement *demux = s->live && s->demux ? gst_object_ref(s->demux) : NULL;
    unlock(s);
    if (demux && *start >= 0) {
        guint64 level = 0;
        if (has_property(demux, "current-level-time-video")) g_object_get(demux, "current-level-time-video", &level, NULL);
        const gint64 loaded = query_position(s) + ms_down(level);
        if (loaded > *end) *end = loaded;
    }
    if (demux) gst_object_unref(demux);
}

EXPORT jlong JNICALL BRIDGE(nSeekableStart)(JNIEnv *e, jclass cls, jlong id) {
    Session *s = find(id);
    if (!s) return -1;
    gint64 a, b;
    seekable(s, &a, &b);
    session_unref(s);
    return a;
}

EXPORT jlong JNICALL BRIDGE(nSeekableEnd)(JNIEnv *e, jclass cls, jlong id) {
    Session *s = find(id);
    if (!s) return -1;
    gint64 a, b;
    seekable(s, &a, &b);
    session_unref(s);
    return b;
}

/** Variants of an adaptive stream (parsed from its manifest by the JVM side): "v:<i>" tracks. */
EXPORT void JNICALL BRIDGE(nSetVariants)(JNIEnv *e, jclass cls, jlong id, jintArray jw, jintArray jh,
                                          jlongArray jb) {
    WITH_SESSION(id, s);
    const jsize n = (*e)->GetArrayLength(e, jw);
    g_mutex_lock(&s->lock);
    s->variantCount = n < MAX_VARIANTS ? n : MAX_VARIANTS;
    (*e)->GetIntArrayRegion(e, jw, 0, s->variantCount, s->variantWidth);
    (*e)->GetIntArrayRegion(e, jh, 0, s->variantCount, s->variantHeight);
    (*e)->GetLongArrayRegion(e, jb, 0, s->variantCount, (jlong *)s->variantBitrate);
    unlock(s);
    gst_bus_post(GST_ELEMENT_BUS(s->pipeline),
                 gst_message_new_application(NULL, gst_structure_new_empty("nucleus-tracks")));
    session_unref(s);
}

/** A DASH EventStream event read from the manifest by the JVM side. */
EXPORT void JNICALL BRIDGE(nAddTimedMetadata)(JNIEnv *e, jclass cls, jlong id, jstring jscheme, jstring jvalue,
                                               jstring jeventId, jstring jdata, jlong startMs, jlong durationMs) {
    WITH_SESSION(id, s);
    const char *scheme = jscheme ? (*e)->GetStringUTFChars(e, jscheme, NULL) : NULL;
    const char *value = jvalue ? (*e)->GetStringUTFChars(e, jvalue, NULL) : NULL;
    const char *eventId = jeventId ? (*e)->GetStringUTFChars(e, jeventId, NULL) : NULL;
    const char *data = jdata ? (*e)->GetStringUTFChars(e, jdata, NULL) : NULL;
    add_event(s, scheme, value, eventId, data, startMs, durationMs);
    if (scheme) (*e)->ReleaseStringUTFChars(e, jscheme, scheme);
    if (value) (*e)->ReleaseStringUTFChars(e, jvalue, value);
    if (eventId) (*e)->ReleaseStringUTFChars(e, jeventId, eventId);
    if (data) (*e)->ReleaseStringUTFChars(e, jdata, data);
    session_unref(s);
}

/* Locks the adaptive demuxer on the variant chosen (or frees it), then drops what it buffered at
 * the other one with a seek to where playback is. Lock held. */
static void apply_variant_locked(Session *s) {
    if (!s->demux) return;
    guint bitrate = 0;
    if (s->variantChoice >= 0 && s->variantChoice < s->variantCount) bitrate = (guint)s->variantBitrate[s->variantChoice];
    g_object_set(s->demux, "min-bitrate", bitrate, "max-bitrate", bitrate, NULL);
    if (has_property(s->demux, "start-bitrate")) g_object_set(s->demux, "start-bitrate", bitrate, NULL);
    if (s->ready && !s->errored && !s->live && !s->seeking) {
        unlock(s);
        const gint64 at = s->presentedMs >= 0 && !s->wantPlaying ? s->presentedMs : query_position(s);
        g_mutex_lock(&s->lock);
        if (!s->seeking) issue_seek_locked(s, at);
    }
}

EXPORT void JNICALL BRIDGE(nSelectTrack)(JNIEnv *e, jclass cls, jlong id, jstring jtrack) {
    WITH_SESSION(id, s);
    const char *track = (*e)->GetStringUTFChars(e, jtrack, NULL);
    const int index = atoi(track + 2);
    g_mutex_lock(&s->lock);
    switch (track[0]) {
        case 'v':
            if (index < s->variantCount) {
                s->variantChoice = index;
                apply_variant_locked(s);
            }
            break;
        case 'a':
            s->audioChoice = index;
            send_selection_locked(s);
            break;
        case 't':
            if (s->textChoice != index) {
                for (guint i = 0; i < s->cues->len; i++) g_free(g_array_index(s->cues, Cue, i).text);
                g_array_set_size(s->cues, 0);
            }
            s->textChoice = index;
            send_selection_locked(s);
            break;
        default:
            break;
    }
    unlock(s);
    (*e)->ReleaseStringUTFChars(e, jtrack, track);
    gst_bus_post(GST_ELEMENT_BUS(s->pipeline),
                 gst_message_new_application(NULL, gst_structure_new_empty("nucleus-tracks")));
    session_unref(s);
}

EXPORT void JNICALL BRIDGE(nClearTrackSelection)(JNIEnv *e, jclass cls, jlong id, jint type) {
    WITH_SESSION(id, s);
    g_mutex_lock(&s->lock);
    switch (type) {
        case 0:
            s->audioChoice = -1;
            send_selection_locked(s);
            break;
        case 1:
            s->variantChoice = -1;
            apply_variant_locked(s);
            break;
        case 2:
            s->textChoice = -1;
            for (guint i = 0; i < s->cues->len; i++) g_free(g_array_index(s->cues, Cue, i).text);
            g_array_set_size(s->cues, 0);
            g_free(s->reportedCues);
            s->reportedCues = NULL;
            send_selection_locked(s);
            break;
        default:
            break;
    }
    unlock(s);
    gst_bus_post(GST_ELEMENT_BUS(s->pipeline),
                 gst_message_new_application(NULL, gst_structure_new_empty("nucleus-tracks")));
    session_unref(s);
}

EXPORT jlong JNICALL BRIDGE(nPosition)(JNIEnv *e, jclass cls, jlong id) {
    Session *s = find(id);
    if (!s) return 0;
    g_mutex_lock(&s->lock);
    const gboolean seeking = s->seeking;
    const gint64 target = s->seekTarget;
    unlock(s);
    const gint64 position = seeking ? target : query_position(s);
    session_unref(s);
    return position;
}

EXPORT jlong JNICALL BRIDGE(nDisplayedFrame)(JNIEnv *e, jclass cls, jlong id) {
    Session *s = find(id);
    if (!s) return -1;
    const gint64 shown = s->presentedMs;
    session_unref(s);
    return shown;
}

EXPORT void JNICALL BRIDGE(nRelease)(JNIEnv *e, jclass cls, jlong id) {
    g_mutex_lock(&g_registryLock);
    Session *s = g_sessions ? g_hash_table_lookup(g_sessions, &id) : NULL;
    if (s) g_hash_table_remove(g_sessions, &id);
    g_mutex_unlock(&g_registryLock);
    if (!s) return;
    // From here on nothing reaches the JVM: a call in flight finishes first (the lock), the
    // next ones see `released`.
    g_rec_mutex_lock(&s->cbLock);
    s->released = TRUE;
    g_rec_mutex_unlock(&s->cbLock);
    // Stops every streaming thread (a stalled HTTP read is cancelled, not waited for).
    gst_element_set_state(s->pipeline, GST_STATE_NULL);
    gst_bus_post(GST_ELEMENT_BUS(s->pipeline), gst_message_new_application(NULL, gst_structure_new_empty("wake")));
    if (s->busThread) g_thread_join(s->busThread);
    TRACE("released session=%" G_GINT64_FORMAT, s->id);
    session_unref(s);
}

EXPORT jint JNICALL BRIDGE(nLiveSessions)(JNIEnv *e, jclass cls) { return g_atomic_int_get(&g_live); }

/* ---- Thumbnails ---- */

/** The frame of [uri] containing [positionMs], turned as displayed: width, height, then ARGB. */
EXPORT jintArray JNICALL BRIDGE(nThumbnail)(JNIEnv *e, jclass cls, jstring juri, jlong positionMs) {
    const char *chars = (*e)->GetStringUTFChars(e, juri, NULL);
    char *uri = chars[0] == '/' ? g_filename_to_uri(chars, NULL, NULL) : g_strdup(chars);
    (*e)->ReleaseStringUTFChars(e, juri, chars);
    if (!uri) return NULL;
    GError *error = NULL;
    GstElement *bin = gst_parse_bin_from_description(
        "videoflip video-direction=auto ! videoconvert ! video/x-raw,format=BGRA ! appsink name=frame sync=false",
        TRUE, &error);
    g_clear_error(&error);
    GstElement *pipeline = gst_element_factory_make("playbin3", NULL);
    if (!bin || !pipeline) {
        if (bin) gst_object_unref(bin);
        if (pipeline) gst_object_unref(pipeline);
        g_free(uri);
        return NULL;
    }
    GstElement *sink = gst_bin_get_by_name(GST_BIN(bin), "frame");
    // Without PLAY_BUFFERING an HTTP source never prerolls a pipeline with no audio branch.
    g_object_set(pipeline, "uri", uri, "video-sink", bin, "flags", PLAY_VIDEO | PLAY_NATIVE_VIDEO | PLAY_BUFFERING, NULL);
    g_free(uri);
    GstSample *sample = NULL;
    if (gst_element_set_state(pipeline, GST_STATE_PAUSED) != GST_STATE_CHANGE_FAILURE &&
        gst_element_get_state(pipeline, NULL, NULL, 10 * GST_SECOND) == GST_STATE_CHANGE_SUCCESS) {
        if (positionMs > 0) {
            gst_element_seek_simple(pipeline, GST_FORMAT_TIME, GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_ACCURATE,
                                    positionMs * GST_MSECOND);
            gst_element_get_state(pipeline, NULL, NULL, 10 * GST_SECOND);
        }
        sample = gst_app_sink_try_pull_preroll(GST_APP_SINK(sink), 5 * GST_SECOND);
    }
    jintArray out = NULL;
    GstVideoInfo info;
    if (sample && gst_video_info_from_caps(&info, gst_sample_get_caps(sample))) {
        GstVideoFrame frame;
        if (gst_video_frame_map(&frame, &info, gst_sample_get_buffer(sample), GST_MAP_READ)) {
            const int w = GST_VIDEO_FRAME_WIDTH(&frame), h = GST_VIDEO_FRAME_HEIGHT(&frame);
            out = (*e)->NewIntArray(e, 2 + w * h);
            if (out) {
                const jint size[2] = {w, h};
                (*e)->SetIntArrayRegion(e, out, 0, 2, size);
                const guint8 *data = GST_VIDEO_FRAME_PLANE_DATA(&frame, 0);
                const int stride = GST_VIDEO_FRAME_PLANE_STRIDE(&frame, 0);
                // BGRA in memory is 0xAARRGGBB read as a little-endian 32-bit word: ARGB ints.
                for (int y = 0; y < h; y++) {
                    (*e)->SetIntArrayRegion(e, out, 2 + y * w, w, (const jint *)(data + (gsize)y * stride));
                }
            }
            gst_video_frame_unmap(&frame);
        }
    }
    if (sample) gst_sample_unref(sample);
    gst_element_set_state(pipeline, GST_STATE_NULL);
    gst_object_unref(sink);
    gst_object_unref(pipeline);
    return out;
}
