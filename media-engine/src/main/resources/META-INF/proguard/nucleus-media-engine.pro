# Keep the desktop JNI bridges: JNI_OnLoad looks them up by name, binds their
# natives by name, and the Windows / macOS backends call back into them.
-keep class dev.nucleusframework.mediaplayer.windows.WindowsMediaBridge {
    *;
}
-keep class dev.nucleusframework.mediaplayer.macos.MacMediaBridge {
    *;
}
