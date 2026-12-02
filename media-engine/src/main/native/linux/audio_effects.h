/*
 * Loudness gain and peaking equalizer on interleaved 32-bit float PCM, processed in place: the
 * same processing as Windows (audio_effect.h), macOS (audio_effects.h), Android and the web, so
 * every platform measures the same output level (`outputLevelDb`).
 *
 * One RBJ peaking biquad per band (Q 1.41, about an octave), transposed direct form II, then the
 * gain, then the RMS level of the result. Parameters come from the JVM thread, samples from
 * GStreamer's streaming thread: both under the effect's mutex (a few biquads per buffer).
 */
#pragma once

#include <glib.h>
#include <math.h>
#include <string.h>

#define AFX_MAX_BANDS 32
#define AFX_MAX_CHANNELS 16

typedef struct {
    double b0, b1, b2, a1, a2;
    double z1[AFX_MAX_CHANNELS], z2[AFX_MAX_CHANNELS];
} AfxBiquad;

typedef struct {
    GMutex lock;
    int channels;
    int rate;
    float gain; /* linear */
    int bandCount;
    float bandHz[AFX_MAX_BANDS];
    float bandDb[AFX_MAX_BANDS];
    int filterCount;
    AfxBiquad filters[AFX_MAX_BANDS];
    gboolean active; /* an effect was asked for: the level is measured from then on */
    gint levelBits;  /* float bits of the last level in dBFS, read without the lock */
} AudioEffects;

static inline void afx_init(AudioEffects *fx) {
    memset(fx, 0, sizeof(*fx));
    g_mutex_init(&fx->lock);
    fx->gain = 1.0f;
    float nan = NAN;
    memcpy(&fx->levelBits, &nan, sizeof(float));
}

static inline void afx_clear(AudioEffects *fx) { g_mutex_clear(&fx->lock); }

/* Rebuilds the filters for the current format; the lock is held. */
static inline void afx_rebuild_locked(AudioEffects *fx) {
    fx->filterCount = 0;
    if (fx->rate <= 0 || fx->channels <= 0) return;
    for (int i = 0; i < fx->bandCount; i++) {
        const double hz = fx->bandHz[i], db = fx->bandDb[i];
        if (db == 0.0 || hz <= 0.0 || hz >= fx->rate / 2.0) continue;
        const double a = pow(10.0, db / 40.0);
        const double w0 = 2.0 * 3.14159265358979 * hz / fx->rate;
        const double alpha = sin(w0) / (2.0 * 1.41);
        const double a0 = 1.0 + alpha / a;
        AfxBiquad *f = &fx->filters[fx->filterCount++];
        memset(f, 0, sizeof(*f));
        f->b0 = (1.0 + alpha * a) / a0;
        f->b1 = (-2.0 * cos(w0)) / a0;
        f->b2 = (1.0 - alpha * a) / a0;
        f->a1 = (-2.0 * cos(w0)) / a0;
        f->a2 = (1.0 - alpha / a) / a0;
    }
}

static inline void afx_set(AudioEffects *fx, float gainDb, const float *hz, const float *db, int count) {
    g_mutex_lock(&fx->lock);
    fx->gain = powf(10.0f, gainDb / 20.0f);
    fx->bandCount = count < AFX_MAX_BANDS ? count : AFX_MAX_BANDS;
    for (int i = 0; i < fx->bandCount; i++) {
        fx->bandHz[i] = hz[i];
        fx->bandDb[i] = db[i];
    }
    fx->active = TRUE;
    afx_rebuild_locked(fx);
    g_mutex_unlock(&fx->lock);
}

static inline void afx_set_format(AudioEffects *fx, int channels, int rate) {
    g_mutex_lock(&fx->lock);
    if (channels != fx->channels || rate != fx->rate) {
        fx->channels = channels > AFX_MAX_CHANNELS ? AFX_MAX_CHANNELS : channels;
        fx->rate = rate;
        afx_rebuild_locked(fx);
    }
    g_mutex_unlock(&fx->lock);
}

/* A flush (seek): the filters' history belongs to the media left behind. */
static inline void afx_reset(AudioEffects *fx) {
    g_mutex_lock(&fx->lock);
    for (int i = 0; i < fx->filterCount; i++) {
        memset(fx->filters[i].z1, 0, sizeof(fx->filters[i].z1));
        memset(fx->filters[i].z2, 0, sizeof(fx->filters[i].z2));
    }
    g_mutex_unlock(&fx->lock);
}

static inline float afx_level_db(AudioEffects *fx) {
    float level;
    gint bits = g_atomic_int_get(&fx->levelBits);
    memcpy(&level, &bits, sizeof(float));
    return level;
}

/* Interleaved samples, in place: filters, gain, then the level of the result. */
static inline void afx_process(AudioEffects *fx, float *s, size_t n) {
    g_mutex_lock(&fx->lock);
    const int channels = fx->channels;
    if (!fx->active || channels <= 0 || n == 0) {
        g_mutex_unlock(&fx->lock);
        return;
    }
    double sum = 0;
    for (size_t i = 0; i < n; i++) {
        const int c = (int)(i % (size_t)channels);
        double x = s[i];
        for (int k = 0; k < fx->filterCount; k++) {
            AfxBiquad *f = &fx->filters[k];
            const double y = f->b0 * x + f->z1[c];
            f->z1[c] = f->b1 * x - f->a1 * y + f->z2[c];
            f->z2[c] = f->b2 * x - f->a2 * y;
            x = y;
        }
        x *= fx->gain;
        s[i] = (float)x;
        sum += x * x;
    }
    g_mutex_unlock(&fx->lock);
    const double rms = sqrt(sum / (double)n);
    float level = rms > 0 ? (float)fmax(-100.0, 20.0 * log10(rms)) : -100.0f;
    gint bits;
    memcpy(&bits, &level, sizeof(float));
    g_atomic_int_set(&fx->levelBits, bits);
}
