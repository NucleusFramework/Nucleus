// The audio effects of a macOS session (MediaPlaybackState.loudnessGainDb and equalizer), the
// same processing as Windows' audio_effect.h: RBJ peaking filters (Q 1.41) then a gain, and the
// RMS level of what comes out (outputLevelDb). Run by an MTAudioProcessingTap on the item's audio
// mix, on Core Audio's thread: parameters are handed over through a try-lock, never waited for.
// AVFoundation applies an audio mix to file-based assets only (not HLS).
#pragma once

#import <AVFoundation/AVFoundation.h>
#import <MediaToolbox/MediaToolbox.h>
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

static AudioEffects *audioEffectsCreate(void) {
    AudioEffects *fx = (AudioEffects *)calloc(1, sizeof(AudioEffects));
    atomic_store(&fx->refs, 1);
    fx->lock = OS_UNFAIR_LOCK_INIT;
    fx->applied = -1;
    fx->gain = 1.0f;
    atomic_store(&fx->levelBits, effectFloatBits(NAN));
    return fx;
}

static void audioEffectsRetain(AudioEffects *fx) { atomic_fetch_add(&fx->refs, 1); }

static void audioEffectsRelease(AudioEffects *fx) {
    if (fx && atomic_fetch_sub(&fx->refs, 1) == 1) free(fx);
}

static void audioEffectsSet(AudioEffects *fx, float gainDb, int count, const float *hz, const float *db) {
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

static float audioEffectsLevel(AudioEffects *fx) {
    const unsigned u = atomic_load(&fx->levelBits);
    float f;
    memcpy(&f, &u, sizeof f);
    return f;
}

// Takes the parameters asked for when they changed and the lock is free; otherwise keeps the
// previous ones for this buffer.
static void audioEffectsUpdate(AudioEffects *fx) {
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
static double audioEffectsChannel(AudioEffects *fx, float *s, size_t frames, size_t stride, int channel) {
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

// ---- MTAudioProcessingTap callbacks -----------------------------------------------------------

static void tapInit(MTAudioProcessingTapRef tap, void *clientInfo, void **storage) {
    audioEffectsRetain((AudioEffects *)clientInfo);
    *storage = clientInfo;
}

static void tapFinalize(MTAudioProcessingTapRef tap) { audioEffectsRelease((AudioEffects *)MTAudioProcessingTapGetStorage(tap)); }

static void tapPrepare(MTAudioProcessingTapRef tap, CMItemCount maxFrames, const AudioStreamBasicDescription *format) {
    AudioEffects *fx = (AudioEffects *)MTAudioProcessingTapGetStorage(tap);
    fx->rate = format->mSampleRate;
    // Only 32-bit float PCM is processed (what AVFoundation hands a tap); anything else passes.
    if (format->mFormatID != kAudioFormatLinearPCM || !(format->mFormatFlags & kAudioFormatFlagIsFloat) ||
        format->mBitsPerChannel != 32) {
        fx->rate = 0;
    }
    fx->applied = -1;
}

static void tapUnprepare(MTAudioProcessingTapRef tap) {}

static void tapProcess(MTAudioProcessingTapRef tap, CMItemCount frames, MTAudioProcessingTapFlags flags,
                       AudioBufferList *buffers, CMItemCount *framesOut, MTAudioProcessingTapFlags *flagsOut) {
    if (MTAudioProcessingTapGetSourceAudio(tap, frames, buffers, flagsOut, NULL, framesOut) != noErr) return;
    AudioEffects *fx = (AudioEffects *)MTAudioProcessingTapGetStorage(tap);
    if (fx->rate <= 0 || *framesOut <= 0) return;
    audioEffectsUpdate(fx);
    double sum = 0;
    size_t samples = 0;
    int channel = 0;
    for (UInt32 b = 0; b < buffers->mNumberBuffers; b++) {
        AudioBuffer *buffer = &buffers->mBuffers[b];
        const size_t stride = buffer->mNumberChannels ? buffer->mNumberChannels : 1;
        const size_t n = buffer->mDataByteSize / sizeof(float) / stride;
        for (size_t c = 0; c < stride && channel < EFFECT_MAX_CHANNELS; c++, channel++) {
            sum += audioEffectsChannel(fx, (float *)buffer->mData + c, n, stride, channel);
            samples += n;
        }
    }
    if (samples == 0) return;
    const double rms = sqrt(sum / (double)samples);
    const float level = rms > 0 ? (float)fmax(-100.0, 20.0 * log10(rms)) : -100.0f;
    atomic_store(&fx->levelBits, effectFloatBits(level));
}

// An audio mix running [fx] on [track], or nil when the tap cannot be made.
static AVAudioMix *audioEffectsMix(AudioEffects *fx, AVAssetTrack *track) {
    MTAudioProcessingTapCallbacks callbacks = {
        .version = kMTAudioProcessingTapCallbacksVersion_0,
        .clientInfo = fx,
        .init = tapInit,
        .finalize = tapFinalize,
        .prepare = tapPrepare,
        .unprepare = tapUnprepare,
        .process = tapProcess,
    };
    MTAudioProcessingTapRef tap = NULL;
    if (MTAudioProcessingTapCreate(kCFAllocatorDefault, &callbacks, kMTAudioProcessingTapCreationFlag_PostEffects,
                                   &tap) != noErr ||
        !tap) {
        return nil;
    }
    AVMutableAudioMixInputParameters *params = [AVMutableAudioMixInputParameters audioMixInputParametersWithTrack:track];
    params.audioTapProcessor = tap;
    CFRelease(tap);
    AVMutableAudioMix *mix = [AVMutableAudioMix audioMix];
    mix.inputParameters = @[ params ];
    return mix;
}
