# NativeView on X11 (Linux)

A `NucleusPlatformView.GtkWidget` embed on GDK's X11 backend (`NUCLEUS_TAO_LINUX_RENDERER=x11`, `GDK_BACKEND=x11`, or an X session) lives in an X window of its own, stacked above the Compose surface. On Wayland nothing changes: the embed is an overlay child of the toplevel and shows through the hole Compose punches in its subsurface. Code: `mount_x11` / `unmount_x11` / `place_x11_popup` in `window-runtime/src/main/native/linux/nucleus_tao_linux_widget.c`.

ComposeNativeWebview#72 (the WebView rendered black on Ubuntu under X11) is what this fixes. Each step below is something that did not work.

## Why the overlay child showed black

Compose renders into a child X window of the GTK toplevel (`nativeAttachX11` in `nucleus_tao_egl.c`), above everything GTK draws into the toplevel. The embed, a client-side child of the toplevel, drew under it; the hole Compose punches is transparent black in a depth-24 window with nothing to blend against.

- **A native GdkWindow raised above the EGL window is not enough.** `gdk_window_ensure_native` on the embed's window makes the GtkOverlay's wrapper of that child an X child of the toplevel too, and it can be stacked above the EGL window, but GTK draws it in the toplevel's paint (Tao turns double buffering off on X11): nothing reached the child's X window, not even a plain cairo fill.
- **A popup window reparented into the host draws its background, then freezes.** GDK paces a toplevel's paints on the compositor's `_NET_WM_FRAME_DRAWN`. Once reparented the popup is no toplevel to the compositor, which never answers: the frame clock stopped after the first frame, the window's empty background, and the page never showed. `gdk_x11_window_set_frame_sync_enabled(FALSE)` fixes it (a standalone GTK program reparenting a WebKit popup shows the same).
- **On the host's own GDK connection the popup broke the pointer.** A GDK toplevel nested in another: the host's EnterNotify back from it carries detail `Inferior`, GDK never took the host for the window under the pointer again and dropped every motion until the next press. Compose lost its hover once the pointer had been over an embed, and the first click after an embed went away landed where the pointer had been. The popups therefore live on a second `GdkDisplay` connected to the same X server (`x11_embed_display`): to the host's connection the popup is a subwindow it does not know, the case GDK handles for foreign children (window manager frames).

## The mechanism

- An empty `GtkEventBox` holder (no visible window) takes the embed's place in the overlay. `get-child-position` gives it the embed's rect, so the rect bookkeeping, `nativeSetFrame` and the input boxes stay as they are; the popup follows the holder's `size-allocate` (and every `nativeSetFrame`, a move alone may not re-allocate it), and its `map`: an embed mounted before its host is shown has a holder that is allocated but not realized, whose origin GTK cannot translate yet, and no later allocation comes. Without the `map` the popup stayed at the host's origin, at the embed's natural size, until the next resize.
- The embed goes into a `GTK_WINDOW_POPUP` (no window manager) on the second display, realized, frame sync off, its XID reparented into the host's toplevel (`XSync` on both connections around it: the window must exist before the host's connection names it, and be reparented before the embed's maps it), then shown and raised. Later embeds are mapped last, on top, as in the composition.
- X routes the pointer over the popup to the embed directly; Compose sees nothing there (no blending on X11: Compose content drawn over that rect is covered).
- Keyboard: a press on the embed (handler connected on the embed itself, which runs before WebKit's, which takes the press) calls `XSetInputFocus` on the popup; a press on the host gives the focus back to the host. The same client keeps the X focus, so the host stays the active window for the window manager. X delivers the press past the host, so when the keyboard changes hands the handler reports it through an input box's `FOCUS_OUT` callback, as when a box loses GTK focus on Wayland: Compose drops its own focus, else a text field kept its caret beside the embed's.
- `nativeDetach` removes the embed from its popup, destroys the popup and removes the holder. NativeView takes no reference on the embed; its owner keeps it alive until `dispose()`.

## E2E

`./gradlew :window-runtime:taoHeadfulTest -Dnucleus.tao.headful.filter="native view"` (X server needed, Xvfb + openbox in CI): clicks, focus and resizes against a `GtkEntry`. `nativeDiagWidgetFrame` asks the X server where the popup is, since the embed shares no toplevel with the host for GTK to translate between. The robot cases assert that a click on a Compose button the embed covers goes to the embed.

`./gradlew :webview:jvmTest --tests '*LinuxX11WebViewTortureTest*'`: the webview torture with `NUCLEUS_TAO_LINUX_RENDERER=x11` (XWayland here). Input is a uinput device, as on Wayland (XTest events do not reach XWayland clients under GNOME); the `visible` scenario reads the window's pixels back with ImageMagick's `import` (the page shows in its slot, follows it, stacks like the composition, leaves nothing behind; Compose follows the pointer back from a page without a click). Before the fix it read `#000000` where the page should be.
