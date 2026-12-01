# Keep the desktop JNI bridges: their natives are registered by name from
# JNI_OnLoad, and the Windows / macOS / Linux backends call back into them.
-keep class dev.nucleusframework.mediaplayer.windows.WindowsNativeBridge {
    *;
}
-keep class dev.nucleusframework.mediaplayer.mac.MacNativeBridge {
    *;
}
-keep class dev.nucleusframework.mediaplayer.linux.LinuxNativeBridge {
    *;
}
