#import <Cocoa/Cocoa.h>
#include <jni.h>
#include "../jni/nucleus_darkmode_detector_jni.h"
#include "../../../../../native-common/nucleus_jni.h"

// Cached JavaVM pointer, set in JNI_OnLoad
static JavaVM *g_jvm = NULL;

// Observer token returned by NSDistributedNotificationCenter
static id g_observer = nil;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    g_jvm = vm;
    return JNI_VERSION_1_8;
}

JNIEXPORT jboolean JNICALL
Java_dev_nucleusframework_darkmodedetector_mac_NativeDarkModeBridge_nativeIsDark(
    JNIEnv *env, jclass clazz) {
    @autoreleasepool {
        NSString *style = [[NSUserDefaults standardUserDefaults]
                            stringForKey:@"AppleInterfaceStyle"];
        if (style != nil &&
            [style rangeOfString:@"dark" options:NSCaseInsensitiveSearch].location != NSNotFound) {
            return JNI_TRUE;
        }
        return JNI_FALSE;
    }
}

JNIEXPORT void JNICALL
Java_dev_nucleusframework_darkmodedetector_mac_NativeDarkModeBridge_nativeStartObserving(
    JNIEnv *env, jclass clazz) {
    if (g_observer != nil) return; // already observing

    g_observer = [[NSDistributedNotificationCenter defaultCenter]
        addObserverForName:@"AppleInterfaceThemeChangedNotification"
                    object:nil
                     queue:nil
                usingBlock:^(NSNotification *note) {
                    @autoreleasepool {
                        NSString *style = [[NSUserDefaults standardUserDefaults]
                                            stringForKey:@"AppleInterfaceStyle"];
                        jboolean isDark = (style != nil &&
                            [style rangeOfString:@"dark" options:NSCaseInsensitiveSearch].location != NSNotFound)
                            ? JNI_TRUE : JNI_FALSE;
                        nucleus_cb_NativeDarkModeBridge_onThemeChanged(g_jvm, isDark);
                    }
                }];
}

JNIEXPORT void JNICALL
Java_dev_nucleusframework_darkmodedetector_mac_NativeDarkModeBridge_nativeStopObserving(
    JNIEnv *env, jclass clazz) {
    if (g_observer != nil) {
        [[NSDistributedNotificationCenter defaultCenter] removeObserver:g_observer];
        g_observer = nil;
    }
}
