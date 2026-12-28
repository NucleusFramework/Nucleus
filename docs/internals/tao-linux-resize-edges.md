# Resize edges of a decorated window (Linux)

A decorated Tao window draws its own title bar, so Nucleus decides which pointer positions resize it: `currentResizeDirection` in `TaoComposeSceneHostLinux.kt`, on the geometry of `ResizeFrameDecoration`. There are two layouts.

## Ring: Wayland, mouse

GTK draws the client-side shadow around the content, and the pointer reaches part of it. A mouse resizes from there only (`hitTestRing`), so the content keeps its edge pixels: a scrollbar flush with the window edge works across its whole width, as in a GTK window and as on Windows, whose side and bottom borders also lie outside the client area.

- **The reachable ring is the CSS `decoration` margin, not the shadow.** GTK's input shape cuts the rest: 10 px of Yaru's and Adwaita's 26. A theme without a margin has no ring, so `nativeLinuxSetCsdCornerRadius` pins it to 10 px along with the radius.
- **Corners** reach 20 px along each edge, GTK 3's `decoration-resize-handle`. The sliver that the rounded corner cuts off the content resizes too: Compose clips it, and a press there would reach nobody.

## Band: everything else

The outer 5 px of the content (16 px for touch) resize (`hitTest`), and where GTK has a ring, that resizes as well. It applies when:

- the window is on X11, which gets no GTK shadow;
- the pointer is a finger, for which 10 px outside the window is too narrow a target;
- GTK left less than 8 px around the content (user CSS outranks the pinned margin), read live from `nativeLinuxContentOrigin`;
- the window is tiled on a desktop other than GNOME: a compositor may cut a tile's shadow, input included, at the tile's edge.

## E2E

`scripts/linux-resize-band-e2e.py <classpath-file> <out-dir>` (needs `gnome-shell`, `dbus-run-session`, `gdbus`, JDK 25) opens `LinuxResizeBandProbeMain` in a private headless GNOME Shell and presses and drags the shell's virtual pointer at each offset from the edges. It exits 1 when a press resizes where the content should get it, or the reverse. Variants: `--x11`, `--dialog`, `--tile`, `--touch`, `--scale 2`, `--theme`, `--desktop sway` (what the app reads from `XDG_CURRENT_DESKTOP`; the compositor stays Mutter). `--part right|others|state` runs one section, so several can run side by side.
