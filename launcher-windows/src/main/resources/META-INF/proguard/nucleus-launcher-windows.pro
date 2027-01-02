# Native code calls onThumbButtonClick on instances of this interface that application
# code implements. ProGuard never sees them constructed or called, so the interface and
# its implementations keep that method.
-keep interface dev.nucleusframework.launcher.windows.ThumbBarClickListener {
    void onThumbButtonClick(int);
}
-keep class * implements dev.nucleusframework.launcher.windows.ThumbBarClickListener {
    void onThumbButtonClick(int);
}
