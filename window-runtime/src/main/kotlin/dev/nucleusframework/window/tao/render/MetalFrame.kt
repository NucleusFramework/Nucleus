package dev.nucleusframework.window.tao.render

import dev.nucleusframework.graalvm.annotations.NativeImageAccess
import dev.nucleusframework.graalvm.annotations.NativeImageAccess.Member

/**
 * Output of `NativeMetalBridge.nativeBeginFrame`. Constructed from the ObjC
 * side via JNI — keep the constructor signature `(JJIIF)V` in sync with
 * `NucleusTaoMetal.m → ensureFrameClassLoaded`.
 *
 * @param drawablePtr retained `id<CAMetalDrawable>`; **must** be released by a
 *   matching `nativePresent` call.
 * @param texturePtr  raw `id<MTLTexture>` to wrap in a Skia `BackendRenderTarget`.
 * @param widthPx, heightPx physical pixels of the texture.
 * @param scale       contentsScale applied to the layer (1.0 / 2.0 / 3.0).
 */
@NativeImageAccess(jni = true, members = [Member.CONSTRUCTORS])
public data class MetalFrame(
    @NativeImageAccess(jni = true)
    val drawablePtr: Long,
    @NativeImageAccess(jni = true)
    val texturePtr: Long,
    @NativeImageAccess(jni = true)
    val widthPx: Int,
    @NativeImageAccess(jni = true)
    val heightPx: Int,
    @NativeImageAccess(jni = true)
    val scale: Float,
)
