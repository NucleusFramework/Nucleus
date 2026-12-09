// The audio effects of a macOS session (MediaPlaybackState.loudnessGainDb and equalizer), the
// same processing as Windows' audio_effect.h: RBJ peaking filters (Q 1.41) then a gain, and the
// RMS level of what comes out (outputLevelDb). Plain C on 32-bit float PCM, run by whoever has the
// audio: an MTAudioProcessingTap for AVPlayer (audio_effects.h), the sample renderer before it
// queues decoded sound (nucleus_sample_renderer_macos.m). Parameters are handed over through a
// try-lock, never waited for.
#pragma once

#include <math.h>
#include <os/lock.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>

#define EFFECT_MAX_BANDS 16
#define EFFECT_MAX_CHANNELS 8

typedef struct {
    double b0, b1, b2, a1, a2;
    double z1[EFFECT_MAX_CHANNELS], z2[EFFECT_MAX_CHANNELS];
} EffectBiquad;

typedef struct {
    atomic_int refs;

    // Asked for, under lock.
    os_unfair_lock lock;
    float gainDb;
    int bandCount;
    float bandHz[EFFECT_MAX_BANDS];
    float bandDb[EFFECT_MAX_BANDS];
    atomic_int generation;

    // Core Audio's thread only.
    int applied;
    double rate;
    float gain;
    int filterCount;
    EffectBiquad filters[EFFECT_MAX_BANDS];

    // The RMS level of the last buffer, in dBFS (float bits); NaN before any.
    atomic_uint levelBits;
} AudioEffects;

static inline unsigned effectFloatBits(float f) {
    unsigned u;
    memcpy(&u, &f, sizeof u);
    return u;
}

static inline AudioEffects *audioEffectsCreate(void) {
    AudioEffects *fx = (AudioEffects *)calloc(1, sizeof(AudioEffects));
    atomic_store(&fx->refs, 1);
    fx->lock = OS_UNFAIR_LOCK_INIT;
    fx->applied = -1;
    fx->gain = 1.0f;
    atomic_store(&fx->levelBits, effectFloatBits(NAN));
    return fx;
}

static inline void audioEffectsRetain(AudioEffects *fx) { atomic_fetch_add(&fx->refs, 1); }

static inline void audioEffectsRelease(AudioEffects *fx) {
    if (fx && atomic_fetch_sub(&fx->refs, 1) == 1) free(fx);
}

static inline void audioEffectsSet(AudioEffects *fx, float gainDb, int count, const float *hz, const float *db) {
    if (count > EFFECT_MAX_BANDS) count = EFFECT_MAX_BANDS;
    os_unfair_lock_lock(&fx->lock);
    fx->gainDb = gainDb;
    fx->bandCount = count;
    for (int i = 0; i < count; i++) {
        fx->bandHz[i] = hz[i];
        fx->bandDb[i] = db[i];
    }
    atomic_fetch_add(&fx->generation, 1);
    os_unfair_lock_unlock(&fx->lock);
}

static inline float audioEffectsLevel(AudioEffects *fx) {
    const unsigned u = atomic_load(&fx->levelBits);
    float f;
    memcpy(&f, &u, sizeof f);
    return f;
}

// Takes the parameters asked for when they changed and the lock is free; otherwise keeps the
// previous ones for this buffer.
static inline void audioEffectsUpdate(AudioEffects *fx) {
    const int generation = atomic_load(&fx->generation);
    if (generation == fx->applied || fx->rate <= 0) return;
    if (!os_unfair_lock_trylock(&fx->lock)) return;
    fx->gain = powf(10.0f, fx->gainDb / 20.0f);
    fx->filterCount = 0;
    for (int i = 0; i < fx->bandCount; i++) {
        const double hz = fx->bandHz[i], gainDb = fx->bandDb[i];
        if (gainDb == 0.0 || hz <= 0.0 || hz >= fx->rate / 2.0) continue;
        const double a = pow(10.0, gainDb / 40.0);
        const double w0 = 2.0 * M_PI * hz / fx->rate;
        const double alpha = sin(w0) / (2.0 * 1.41);
        const double a0 = 1.0 + alpha / a;
        EffectBiquad *f = &fx->filters[fx->filterCount++];
        memset(f, 0, sizeof *f);
        f->b0 = (1.0 + alpha * a) / a0;
        f->b1 = (-2.0 * cos(w0)) / a0;
        f->b2 = (1.0 - alpha * a) / a0;
        f->a1 = (-2.0 * cos(w0)) / a0;
        f->a2 = (1.0 - alpha / a) / a0;
    }
    fx->applied = generation;
    os_unfair_lock_unlock(&fx->lock);
}

// One channel's samples (stride apart), in place; returns their sum of squares.
static inline double audioEffectsChannel(AudioEffects *fx, float *s, size_t frames, size_t stride, int channel) {
    double sum = 0;
    for (size_t i = 0; i < frames; i++) {
        double x = s[i * stride];
        for (int k = 0; k < fx->filterCount; k++) {
            EffectBiquad *f = &fx->filters[k];
            const double y = f->b0 * x + f->z1[channel];
            f->z1[channel] = f->b1 * x - f->a1 * y + f->z2[channel];
            f->z2[channel] = f->b2 * x - f->a2 * y;
            x = y;
        }
        x *= fx->gain;
        s[i * stride] = (float)x;
        sum += x * x;
    }
    return sum;
}

// Interleaved float PCM in place, at [rate] Hz: the effects, then the level of what comes out.
static inline void audioEffectsProcessInterleaved(AudioEffects *fx, float *samples, size_t frames, int channels, double rate) {
    if (frames == 0 || channels <= 0) return;
    if (fx->rate != rate) {
        fx->rate = rate;
        fx->applied = -1;
    }
    audioEffectsUpdate(fx);
    double sum = 0;
    const int n = channels < EFFECT_MAX_CHANNELS ? channels : EFFECT_MAX_CHANNELS;
    for (int c = 0; c < n; c++) sum += audioEffectsChannel(fx, samples + c, frames, (size_t)channels, c);
    const double rms = sqrt(sum / (double)(frames * (size_t)n));
    const float level = rms > 0 ? (float)fmax(-100.0, 20.0 * log10(rms)) : -100.0f;
    atomic_store(&fx->levelBits, effectFloatBits(level));
}

