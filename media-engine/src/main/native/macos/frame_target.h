// Frames drawn by Metal into one IOSurface that window-runtime's TextureView imports: shared by
// the AVPlayer sessions (nucleus_mediaplayer_macos.m) and the sample renderer
// (nucleus_sample_renderer_macos.m). Nothing is copied on the CPU.
#pragma once

#import <CoreVideo/CoreVideo.h>
#import <Foundation/Foundation.h>
#import <IOSurface/IOSurface.h>
#import <Metal/Metal.h>

// The process's Metal device, queue and pipeline; NO when there is no Metal device.
BOOL nmEnsureMetal(void);

// One session's target: the IOSurface its frames are drawn into, with the track's rotation.
// Not thread-safe: one caller at a time.
@interface NMFrameTarget : NSObject
// The surface frames are drawn into, NULL before the first; owned by the target.
@property(nonatomic, readonly) IOSurfaceRef surface;
// nil when there is no Metal device.
- (instancetype)init;
// Displayed -> stored, centred normalised coordinates (quarter turns and mirrors): M^T of the
// track's preferred transform, row-major.
- (void)setMatrixA:(float)a b:(float)b c:(float)c d:(float)d;
// The size [buffer] is shown at, the rotation applied.
- (void)displaySizeOf:(CVPixelBufferRef)buffer width:(int *)width height:(int *)height;
// Draws [buffer] (BGRA, IOSurface-backed) and waits for the GPU; *announced is set when the
// surface was (re)allocated and must be handed to the JVM again. NO when nothing was drawn.
- (BOOL)draw:(CVPixelBufferRef)buffer announced:(BOOL *)announced;
// Frees the surface and the texture cache; the JVM's TextureViewSource keeps its own reference.
- (void)invalidate;
@end
