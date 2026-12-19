# Types of these packages cross the JNI boundary beyond the bridge objects themselves.
# The model and the center sit directly in the notification package, so that package is
# named without its subpackages, which belong to the other notification modules.
-keep class dev.nucleusframework.notification.* { *; }
-keep class dev.nucleusframework.notification.macos.** { *; }
