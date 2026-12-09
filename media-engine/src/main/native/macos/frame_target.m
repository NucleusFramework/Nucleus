#import "frame_target.h"

// One full-screen triangle; the fragment maps a displayed coordinate back to the stored frame
// through the inverse of the track's rotation (preferredTransform), centred on the picture.
static NSString *const kShader =
    @"#include <metal_stdlib>\n"
     "using namespace metal;\n"
     "struct V { float4 position [[position]]; float2 uv; };\n"
     "vertex V vs(uint id [[vertex_id]]) {\n"
     "  float2 p = float2((id << 1) & 2, id & 2);\n"
     "  V v; v.position = float4(p * 2.0 - 1.0, 0.0, 1.0); v.uv = float2(p.x, 1.0 - p.y); return v;\n"
     "}\n"
     "fragment half4 fs(V in [[stage_in]], texture2d<half> frame [[texture(0)]],\n"
     "                  constant float4 &m [[buffer(0)]]) {\n"
     "  constexpr sampler s(coord::normalized, filter::nearest, address::clamp_to_edge);\n"
     "  float2 d = in.uv - 0.5;\n"
     "  float2 src = float2(m.x * d.x + m.y * d.y, m.z * d.x + m.w * d.y) + 0.5;\n"
     "  return half4(frame.sample(s, src).rgb, 1.0h);\n"
     "}\n";

static id<MTLDevice> g_device;
static id<MTLCommandQueue> g_commands;
static id<MTLRenderPipelineState> g_pipeline;

BOOL nmEnsureMetal(void) {
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        id<MTLDevice> device = MTLCreateSystemDefaultDevice();
        if (!device) return;
        NSError *error = nil;
        id<MTLLibrary> library = [device newLibraryWithSource:kShader options:nil error:&error];
        if (!library) return;
        MTLRenderPipelineDescriptor *desc = [MTLRenderPipelineDescriptor new];
        desc.vertexFunction = [library newFunctionWithName:@"vs"];
        desc.fragmentFunction = [library newFunctionWithName:@"fs"];
        desc.colorAttachments[0].pixelFormat = MTLPixelFormatBGRA8Unorm;  // what TextureView imports
        id<MTLRenderPipelineState> pipeline = [device newRenderPipelineStateWithDescriptor:desc error:&error];
        if (!pipeline) return;
        g_device = device;
        g_commands = [device newCommandQueue];
        g_pipeline = pipeline;
    });
    return g_pipeline != nil;
}

@implementation NMFrameTarget {
    float _matrix[4];
    CVMetalTextureCacheRef _textureCache;
    IOSurfaceRef _surface;
    id<MTLTexture> _target;
}

- (instancetype)init {
    if (!nmEnsureMetal()) return nil;
    if ((self = [super init])) {
        _matrix[0] = 1;
        _matrix[1] = 0;
        _matrix[2] = 0;
        _matrix[3] = 1;
        if (CVMetalTextureCacheCreate(kCFAllocatorDefault, nil, g_device, nil, &_textureCache) != kCVReturnSuccess) {
            return nil;
        }
    }
    return self;
}

- (IOSurfaceRef)surface {
    return _surface;
}

- (void)setMatrixA:(float)a b:(float)b c:(float)c d:(float)d {
    _matrix[0] = a;
    _matrix[1] = b;
    _matrix[2] = c;
    _matrix[3] = d;
}

- (void)displaySizeOf:(CVPixelBufferRef)buffer width:(int *)width height:(int *)height {
    const size_t bw = CVPixelBufferGetWidth(buffer), bh = CVPixelBufferGetHeight(buffer);
    // The stored frame through the rotation: a quarter turn swaps the sides.
    const BOOL swaps = _matrix[0] == 0;
    *width = (int)(swaps ? bh : bw);
    *height = (int)(swaps ? bw : bh);
}

- (BOOL)ensureWidth:(int)w height:(int)h announced:(BOOL *)changed {
    if (_surface && (int)IOSurfaceGetWidth(_surface) == w && (int)IOSurfaceGetHeight(_surface) == h) return YES;
    if (_surface) {
        CFRelease(_surface);
        _surface = NULL;
        _target = nil;
    }
    NSDictionary *props = @{
        (id)kIOSurfaceWidth : @(w),
        (id)kIOSurfaceHeight : @(h),
        (id)kIOSurfaceBytesPerElement : @4,
        (id)kIOSurfaceBytesPerRow : @(IOSurfaceAlignProperty(kIOSurfaceBytesPerRow, (size_t)w * 4)),
        (id)kIOSurfacePixelFormat : @((int)'BGRA'),
    };
    _surface = IOSurfaceCreate((__bridge CFDictionaryRef)props);
    if (!_surface) return NO;
    MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm
                                                                                    width:(NSUInteger)w
                                                                                   height:(NSUInteger)h
                                                                                mipmapped:NO];
    desc.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
    desc.storageMode = MTLStorageModeShared;
    _target = [g_device newTextureWithDescriptor:desc iosurface:_surface plane:0];
    if (!_target) {
        CFRelease(_surface);
        _surface = NULL;
        return NO;
    }
    *changed = YES;
    return YES;
}

- (BOOL)draw:(CVPixelBufferRef)buffer announced:(BOOL *)announced {
    if (!_textureCache) return NO;
    const size_t bw = CVPixelBufferGetWidth(buffer), bh = CVPixelBufferGetHeight(buffer);
    int w, h;
    [self displaySizeOf:buffer width:&w height:&h];
    if (![self ensureWidth:w height:h announced:announced]) return NO;

    CVMetalTextureRef frame = NULL;
    if (CVMetalTextureCacheCreateTextureFromImage(kCFAllocatorDefault, _textureCache, buffer, nil,
                                                  MTLPixelFormatBGRA8Unorm, bw, bh, 0, &frame) != kCVReturnSuccess ||
        !frame) {
        return NO;
    }
    id<MTLTexture> source = CVMetalTextureGetTexture(frame);
    MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
    pass.colorAttachments[0].texture = _target;
    pass.colorAttachments[0].loadAction = MTLLoadActionDontCare;
    pass.colorAttachments[0].storeAction = MTLStoreActionStore;
    id<MTLCommandBuffer> commands = [g_commands commandBuffer];
    id<MTLRenderCommandEncoder> encoder = [commands renderCommandEncoderWithDescriptor:pass];
    [encoder setRenderPipelineState:g_pipeline];
    [encoder setFragmentTexture:source atIndex:0];
    // M^T, row-major: src = M^T d.
    const float inverse[4] = {_matrix[0], _matrix[1], _matrix[2], _matrix[3]};
    [encoder setFragmentBytes:inverse length:sizeof inverse atIndex:0];
    [encoder drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    [encoder endEncoding];
    [commands commit];
    // TextureView copies the surface when it draws: it must hold the whole frame by onFrame.
    [commands waitUntilCompleted];
    CFRelease(frame);
    // The cache keeps textures of past frames until flushed.
    CVMetalTextureCacheFlush(_textureCache, 0);
    return commands.status == MTLCommandBufferStatusCompleted;
}

- (void)invalidate {
    _target = nil;
    if (_surface) CFRelease(_surface);
    _surface = NULL;
    if (_textureCache) CFRelease(_textureCache);
    _textureCache = NULL;
}

- (void)dealloc {
    [self invalidate];
}

@end
