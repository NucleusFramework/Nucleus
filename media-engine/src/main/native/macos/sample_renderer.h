// The sample renderer of the demuxed sessions (nucleus_sample_renderer_macos.m), and what it
// shares with the AVPlayer backend's JNI glue (nucleus_mediaplayer_macos.m).
#pragma once

#import <Foundation/Foundation.h>
#include <jni.h>

// The calling thread's JNIEnv (GCD and VideoToolbox threads are attached once, as daemons).
JNIEnv *nmEnv(void);

// NUCLEUS_MEDIA_TRACE=1.
BOOL nmTrace(void);

// Resolves the sample bridge's callbacks; called from JNI_OnLoad.
BOOL nmSampleRendererOnLoad(JNIEnv *e);

// Renderers not yet released (the torture's leak oracle counts them with the sessions).
int nmSampleRendererLive(void);
