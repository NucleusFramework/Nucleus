// The audio effects of an AVPlayer session: the processing of audio_effects_dsp.h run by an
// MTAudioProcessingTap on the item's audio mix, on Core Audio's thread. AVFoundation applies an
// audio mix to file-based assets only (not HLS).
#pragma once

#import <AVFoundation/AVFoundation.h>
#import <MediaToolbox/MediaToolbox.h>

#include "audio_effects_dsp.h"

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
