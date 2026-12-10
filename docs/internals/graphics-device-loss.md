# Graphics device loss (#1045)

A GPU reset, a driver update or reset, a removed adapter or (NVIDIA) video memory
purged across a suspend/resume kills every GL context of the process while the
process itself survives. Before #1045 nothing noticed: windows stayed blank and
the only way out was a restart. Now the window runtime rebuilds every renderer
in place — the native windows, the Compose scenes, their compositions and their
state all stay — and tells the application once per loss:

```kotlin
nucleusApplication(args) {
    onGraphicsDeviceLost { recovered ->
        if (!recovered) restartTheApp()
    }
}
```

The listener runs on the Tao event-loop thread. Windows and Linux report it;
macOS never does (the OS relaunches an app whose GPU goes away,
`GPUEjectPolicy`).

## Shared pieces

- `GraphicsRecoveryHost` (`window-runtime/.../tao/GraphicsRecoveryHost.kt`): what
  a renderer offers to a recovery — `stopGraphics` (no frame until resumed),
  `releaseGraphics` (drop the lost GPU objects, return the action that rebuilds
  them), `resumeGraphics`.
- `TaoApplication.reportGraphicsDeviceLost(recovered)`: one report per loss,
  delivered to the listener (or held until one registers). A `false` latches:
  later losses of the same dead device are not reported again.
- Each platform owns a coordinator that runs one attempt at a time on the event
  loop, outside the render pass that saw the loss: `WindowsGraphicsRecovery`,
  `LinuxGraphicsRecovery`.

## Windows (ANGLE / Direct3D 11)

ANGLE shares one `EGLDisplay` across the process. After a device removal it
rejects `eglDestroy*`, `eglChooseConfig` and `eglCreate*` with
`EGL_CONTEXT_LOST`, and only a full `eglTerminate` clears the lost flag — which
ANGLE performs only once no context is current on any thread. So the recovery
stops every host, abandons every Skia context, unbinds every context (window
surfaces, NativeView overlay pbuffers, texture imports) on every thread that
bound one, terminates the display, and rebuilds every host with
`nativeResetDisplay`. DWM can still be restoring composition when EGL is back,
so transparency is re-applied with retries. Verified with real
`dxcap -forcetdr` runs (regular, transparent and tray windows, owned popups,
standalone panels, WebView2 overlays, D3D11 texture imports): see PR #1045.

## Linux (EGL, desktop GL)

### Detection

Every Linux renderer — window scene (`TaoComposeSceneHostLinux`), native popup
layer (`TaoPopupSceneLayerLinux`), standalone panel
(`TaoStandalonePopupHostLinux`) — owns a private EGL context. A reset is only
observable on a **robust** context, so `create_gl_context`
(`nucleus_tao_egl.c`) asks for one first, for each profile it tries:

- `EGL_CONTEXT_FLAGS_KHR = EGL_CONTEXT_OPENGL_ROBUST_ACCESS_BIT_KHR` and
  `EGL_CONTEXT_OPENGL_RESET_NOTIFICATION_STRATEGY_KHR = EGL_LOSE_CONTEXT_ON_RESET_KHR`
  (the `EGL_KHR_create_context` form, accepted by EGL 1.5 drivers too);
- `EGL_GENERATE_RESET_ON_VIDEO_MEMORY_PURGE_NV` when the display offers
  `EGL_NV_robustness_video_memory_purge`: without it NVIDIA silently drops VRAM
  across a suspend/resume (or a VT switch) and the context keeps drawing
  garbage textures, reporting nothing;
- a plain context if the driver refuses (no detection then, the old behaviour).

`NUCLEUS_TAO_ROBUST_CONTEXT=0` forces plain contexts.

The native side latches the first loss per attachment (`EglAttachment.lost`,
atomic): `EGL_CONTEXT_LOST` from `eglMakeCurrent` / `eglSwapBuffers` /
swap-with-damage, or a non-`GL_NO_ERROR` `glGetGraphicsResetStatus` (resolved
as the GL 4.5 name, then the ARB / KHR / EXT spellings). Latching matters:
ARB_robustness reports a reset only until it completes and `GL_NO_ERROR` after,
so a status read once must not be read again. `nativeContextLossStatus` returns
the latched code and polls the GL status when the context is current on the
calling thread. It is checked:

- by the render pass, right after `nativeMakeCurrent`, before Skia records
  anything onto the dead context;
- by the swap thread, after each present: a reset that hits a static window
  shows there first, and a static window would not render another frame to
  notice it;
- by popup layers and standalone panels after their make-current and present.

### Recovery

Unlike ANGLE, a lost robust context can be destroyed and a new one created
straight away: no shared display to terminate. A GPU reset loses every context
at once, though, and a context that has not drawn since only notices on its
next frame, so `LinuxGraphicsRecovery` rebuilds **every** registered renderer
on the first loss and reports once:

1. `stopGraphics` on all of them (no frame until resumed).
2. `releaseGraphics`: the window host does what `suspendGpu` does for a hidden
   Wayland window — joins the swap thread, then **abandons** the Skia
   `DirectContext` before closing surfaces, TextureView imports and the context
   (freeing GL objects through a reset context is calling into it), and detaches
   the EGL attachment (`eglDestroySurface` / `eglDestroyContext` work on a lost
   context; the X11 child window or the Wayland subsurface goes with it).
3. The rebuild is the attach path: `attachGpu` (new robust context, new child
   window or subsurface, new `DirectContext`, new swap thread, TextureView host
   republished so the composition re-imports), plus a full present and the
   opaque region re-pushed. Popup layers re-run their WINDOW_READY attach;
   standalone panels attach a fresh context to the same X11 panel.
4. A rebuild that throws (the driver is not back yet — NVIDIA after a resume,
   amdgpu mid-recovery) leaves that renderer stopped; it is retried every
   200 ms for 10 s, then the loss is reported unrecovered. A renderer that loses
   its fresh context during the attempt joins it again (still one report).
5. More than 5 losses within 5 min: the device is considered gone and the loss
   is reported unrecovered.

A Wayland window hidden at the time (`gpuSuspended`) has nothing to rebuild:
`resumeGpu` attaches a fresh context when it is shown.

### Verification

`LinuxGraphicsRecoveryTest` covers the coordinator (one report for many
renderers, retries, timeout, a renderer lost again mid-attempt or closed
mid-attempt, the loss-rate limit). The headful E2E is
`LinuxGraphicsDeviceLossHeadfulCases` (`-Dnucleus.tao.headful.filter="#1045"`):

- a window: the loss is injected, then the cases check one `recovered = true`, a
  new Skia context, a rebuilt EGL context that reads as not lost, frames drawn
  after it from the **same** composition (a `remember`ed token), and the centre
  pixel read back from the GPU (Skia `readPixels` on the frame the new context
  drew, before the swap) in the new colour, with the same read before the loss
  as a control;
- a window with an open native popup layer: both rebuilt, the popup renders
  again on a context that reads as not lost, one report;
- a real GPU reset, opt-in with `NUCLEUS_TAO_DEBUG_GPU_HANG=1`: a fragment shader
  looping ~2^31 times per pixel is submitted on the window's own context; the
  driver's watchdog resets the channel and the robust context reports
  `GL_GUILTY_CONTEXT_RESET`. No root needed, but the screen can stall for the
  driver's timeout.

The simulated loss latches `GL_UNKNOWN_CONTEXT_RESET` without touching the GPU
— what an innocent context sees after another client reset the GPU — so it runs
on every driver, llvmpipe on CI included.

Results (RTX 5060 Ti, NVIDIA 595.112.07, GNOME on Wayland, robust contexts
granted with the video-memory-purge attribute):

| Case | native Wayland | X11 (XWayland) |
|---|---|---|
| simulated loss, one window | pass, GPU read-back before/after | pass, GPU read-back before/after |
| simulated loss, open native popup layer | pass | pass |
| real GPU reset (`NUCLEUS_TAO_DEBUG_GPU_HANG=1`) | pass in 6.2 s | pass in 5.4 s |

For the real reset the kernel logs `NVRM: Xid 109 … name=java … CTX SWITCH
TIMEOUT` (the channel watchdog), the context reports `GL_GUILTY_CONTEXT_RESET`
(0x8253), and the window draws the new colour on its rebuilt context, with the
same composition, in the same JVM. The desktop stalled for the watchdog's
timeout and nothing else was affected. Not covered here: an AMD
(`amdgpu_gpu_recover`) or Intel (`i915_wedged`) reset, which need root, and a
real NVIDIA suspend/resume purge.

### Traps and what did not work

- **Screen read-back under GNOME XWayland is black for an NVIDIA GL window**,
  before any loss: the AWT Robot (and `import -window root`) cannot see it. The
  E2E therefore reads the frame back from the GPU, and reads the screen only
  where a capture before the loss sees the window (a real X server such as the
  CI's Xvfb + openbox); otherwise it reports the screen check inconclusive.
- **Xvfb without a window manager**: windows often never get a real size
  (`hasRealFramePx` times out), before anything #1045 does. CI runs openbox.
- GNOME refuses `org.gnome.Shell.Screenshot` to other clients
  (`ScreenshotArea is not allowed`).
- Checking the loss only in the render pass is not enough: a static window
  renders no further frame, so the swap thread checks after every present.
