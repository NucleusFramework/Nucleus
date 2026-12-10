// Power state, power events and before-suspend / before-shutdown handlers on macOS.
//
// One monitor thread per generation, with its own CFRunLoop (attached to the JVM as a daemon for
// its whole life). Sources:
//   - IORegisterForSystemPower: kIOMessageCanSystemSleep is allowed at once (never vetoed);
//     kIOMessageSystemWillSleep runs the handlers, then IOAllowPowerChange (that handshake is the
//     delay, so setInhibitors holds nothing: it only picks the budget); kIOMessageSystemHasPoweredOn
//     is Resumed (WillPowerOn comes before the devices are up). Slept time = the change of
//     mach_continuous_time - mach_absolute_time across the two.
//   - IOPSNotificationCreateRunLoopSource: power source and IOPSGetBatteryWarningLevel.
//   - The distributed com.apple.screenIsLocked / com.apple.screenIsUnlocked notifications, with
//     CGSessionCopyCurrentDictionary for the value at start.
//   - NSProcessInfo: Low Power Mode (macOS 12+) and the thermal state.
//   - NSWorkspace (AppKit, main thread): WillPowerOff and ScreensDidSleep / ScreensDidWake. Only
//     when NSApp exists (Tao): a headless process has no AppKit run loop to deliver them, so those
//     capabilities are left out. AppKit is reached through the runtime, never linked.
//
// Notifications arriving on other threads only post a refresh block to the monitor's run loop:
// every Java call but the shutdown one happens on the monitor thread.

#include "nucleus_system_info_common.h"
#include "../../../../../native-common/nucleus_jni.h"

#import <Foundation/Foundation.h>
#include <CoreFoundation/CoreFoundation.h>
#include <CoreGraphics/CoreGraphics.h>
#include <IOKit/IOKitLib.h>
#include <IOKit/IOMessage.h>
#include <IOKit/ps/IOPowerSources.h>
#include <IOKit/ps/IOPSKeys.h>
#include <IOKit/pwr_mgt/IOPMLib.h>
#include <dlfcn.h>
#include <mach/mach_time.h>
#include <objc/message.h>
#include <pthread.h>
#include <stdatomic.h>
#include "../jni/nucleus_system_info_jni.h"

// Slots and codes mirrored in PowerMonitor.kt (powerStateOf / powerEventOf).
#define SLOT_SOURCE       0
#define SLOT_BATTERY_LOW  1
#define SLOT_LOW_POWER    2
#define SLOT_LOCKED       3
#define SLOT_DISPLAY_ON   4
#define SLOT_THERMAL      5
#define SLOT_CAPABILITIES 6
#define SLOT_COUNT        7

#define SOURCE_UNKNOWN 0
#define SOURCE_AC      1
#define SOURCE_BATTERY 2

#define EVENT_RESUMED 2

// PowerCapability ordinals.
#define CAP_SUSPEND_EVENTS    (1 << 0)
#define CAP_SUSPEND_HANDLERS  (1 << 1)
#define CAP_SHUTDOWN_EVENTS   (1 << 2)
#define CAP_SHUTDOWN_HANDLERS (1 << 3)
#define CAP_POWER_SOURCE      (1 << 4)
#define CAP_BATTERY_LOW       (1 << 5)
#define CAP_LOW_POWER_MODE    (1 << 6)
#define CAP_SCREEN_LOCK       (1 << 7)
#define CAP_DISPLAY_STATE     (1 << 8)
#define CAP_THERMAL_STATE     (1 << 9)

// An unanswered kIOMessageSystemWillSleep costs the machine 30 s: stay well under it.
#define SUSPEND_BUDGET_MS  20000
// The main thread is held while the shutdown handlers run: keep loginwindow's wait short.
#define SHUTDOWN_BUDGET_MS 5000

// ---------------------------------------------------------------------------
// AppKit through the runtime
// ---------------------------------------------------------------------------

// Declared only so the selectors type-check; the classes come from AppKit when it is loaded.
@protocol NucleusPowerWorkspace
- (NSNotificationCenter *)notificationCenter;
@end

static NSString *const kWillPowerOff = @"NSWorkspaceWillPowerOffNotification";
static NSString *const kScreensDidSleep = @"NSWorkspaceScreensDidSleepNotification";
static NSString *const kScreensDidWake = @"NSWorkspaceScreensDidWakeNotification";
static NSString *const kScreenLocked = @"com.apple.screenIsLocked";
static NSString *const kScreenUnlocked = @"com.apple.screenIsUnlocked";

// NSApp exists: AppKit is loaded and an application object runs the main thread (Tao).
static int appKitRunning(void) {
    void **app = (void **)dlsym(RTLD_DEFAULT, "NSApp");
    return app && *app;
}

static NSNotificationCenter *workspaceCenter(void) {
    Class cls = NSClassFromString(@"NSWorkspace");
    if (!cls) return nil;
    id workspace = ((id (*)(id, SEL))objc_msgSend)(cls, sel_registerName("sharedWorkspace"));
    return [(id<NucleusPowerWorkspace>)workspace notificationCenter];
}

// ---------------------------------------------------------------------------
// State reads
// ---------------------------------------------------------------------------

// Set from the notifications (any thread), seeded at start. -1 unknown.
static _Atomic int screenLocked = -1;
static _Atomic int displayOn = -1;

static int readScreenLocked(void) {
    CFDictionaryRef session = CGSessionCopyCurrentDictionary();
    if (!session) return -1;
    // The key is only there while the screen is locked.
    CFBooleanRef locked = CFDictionaryGetValue(session, CFSTR("CGSSessionScreenIsLocked"));
    int result = (locked && CFGetTypeID(locked) == CFBooleanGetTypeID() && CFBooleanGetValue(locked)) ? 1 : 0;
    CFRelease(session);
    return result;
}

static int readPowerSource(void) {
    CFTypeRef info = IOPSCopyPowerSourcesInfo();
    if (!info) return SOURCE_UNKNOWN;
    CFStringRef type = IOPSGetProvidingPowerSourceType(info);
    int source = SOURCE_UNKNOWN;
    if (type) {
        if (CFEqual(type, CFSTR(kIOPMACPowerKey))) source = SOURCE_AC;
        else if (CFEqual(type, CFSTR(kIOPMBatteryPowerKey)) || CFEqual(type, CFSTR(kIOPMUPSPowerKey))) source = SOURCE_BATTERY;
    }
    CFRelease(info);
    return source;
}

static void readState(int withAppKit, int locked, int display, jint values[SLOT_COUNT]) {
    @autoreleasepool {
        int caps = CAP_POWER_SOURCE | CAP_BATTERY_LOW | CAP_THERMAL_STATE;
        values[SLOT_SOURCE] = readPowerSource();
        values[SLOT_BATTERY_LOW] = IOPSGetBatteryWarningLevel() != kIOPSLowBatteryWarningNone ? 1 : 0;

        NSProcessInfo *process = [NSProcessInfo processInfo];
        values[SLOT_LOW_POWER] = -1;
        if (@available(macOS 12.0, *)) {
            values[SLOT_LOW_POWER] = process.lowPowerModeEnabled ? 1 : 0;
            caps |= CAP_LOW_POWER_MODE;
        }
        // NSProcessInfoThermalState is nominal, fair, serious, critical: ThermalState's ordinals.
        values[SLOT_THERMAL] = (jint)process.thermalState;

        values[SLOT_LOCKED] = locked;
        if (values[SLOT_LOCKED] >= 0) caps |= CAP_SCREEN_LOCK;

        values[SLOT_DISPLAY_ON] = -1;
        if (withAppKit) {
            values[SLOT_DISPLAY_ON] = display;
            if (values[SLOT_DISPLAY_ON] >= 0) caps |= CAP_DISPLAY_STATE;
            caps |= CAP_SHUTDOWN_EVENTS | CAP_SHUTDOWN_HANDLERS;
        }
        values[SLOT_CAPABILITIES] = caps;
    }
}

static int readDisplayOn(int withAppKit) {
    return withAppKit ? (CGDisplayIsAsleep(CGMainDisplayID()) ? 0 : 1) : -1;
}

static jintArray toJava(JNIEnv *env, const jint values[SLOT_COUNT]) {
    jintArray result = (*env)->NewIntArray(env, SLOT_COUNT);
    if (!result) return NULL;
    (*env)->SetIntArrayRegion(env, result, 0, SLOT_COUNT, values);
    return result;
}

JNIEXPORT jintArray JNICALL
Java_dev_nucleusframework_systeminfo_macos_NativeMacOsSystemInfoBridge_nativeQueryPower(
    JNIEnv *env, jclass clazz) {
    (void)clazz;
    int withAppKit = appKitRunning();
    jint values[SLOT_COUNT];
    readState(withAppKit, readScreenLocked(), readDisplayOn(withAppKit), values);
    // The one-shot read cannot see events, but says which ones a monitor would deliver.
    values[SLOT_CAPABILITIES] |= CAP_SUSPEND_EVENTS | CAP_SUSPEND_HANDLERS;
    return toJava(env, values);
}

// ---------------------------------------------------------------------------
// JNI targets, resolved once per process
// ---------------------------------------------------------------------------

static JavaVM *jvm;
static jclass bridge;            // global ref, never released
static jmethodID onState;        // (J[I)V
static jmethodID onEvent;        // (JIJ)V
static jmethodID onSuspending;   // (JJ)V
static jmethodID onShuttingDown; // (JJ)V

static int resolveJni(JNIEnv *env, jclass clazz) {
    if (bridge) return 1;
    (*env)->GetJavaVM(env, &jvm);
    onState = (*env)->GetStaticMethodID(env, clazz, "onPowerState", "(J[I)V");
    onEvent = onState ? (*env)->GetStaticMethodID(env, clazz, "onPowerEvent", "(JIJ)V") : NULL;
    onSuspending = onEvent ? (*env)->GetStaticMethodID(env, clazz, "onPowerSuspending", "(JJ)V") : NULL;
    onShuttingDown = onSuspending ? (*env)->GetStaticMethodID(env, clazz, "onPowerShuttingDown", "(JJ)V") : NULL;
    if (!onShuttingDown) {
        nucleus_jni_clear_exception(env);
        return 0;
    }
    bridge = (*env)->NewGlobalRef(env, clazz);
    return bridge != NULL;
}

// ---------------------------------------------------------------------------
// Monitor
// ---------------------------------------------------------------------------

typedef struct {
    jlong generation;
    int withAppKit;
    _Atomic int stopped;
    dispatch_semaphore_t ready;
    int startedOk;

    // Owned by the monitor thread.
    JNIEnv *env;
    CFRunLoopRef loop;
    io_connect_t rootPort;
    IONotificationPortRef notifyPort;
    io_object_t notifier;
    CFRunLoopSourceRef psSource;
    CFRunLoopSourceRef keepAlive;
    const void *observers[8]; // CFBridgingRetain'd observer tokens
    CFTypeRef centers[8];     // the center each token was added to
    int observerCount;

    jint last[SLOT_COUNT];
    int hasLast;
    int hasSuspendMark;
    uint64_t suspendMark;     // mach_continuous_time - mach_absolute_time at WillSleep
} Monitor;

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static Monitor *current;      // the running generation, under [lock]
static _Atomic int suspendInhibit;
static _Atomic int shutdownInhibit;

static void publish(Monitor *m) {
    jint values[SLOT_COUNT];
    readState(m->withAppKit, atomic_load(&screenLocked), atomic_load(&displayOn), values);
    if (m->rootPort) values[SLOT_CAPABILITIES] |= CAP_SUSPEND_EVENTS | CAP_SUSPEND_HANDLERS;
    if (m->hasLast && memcmp(values, m->last, sizeof(values)) == 0) return;
    memcpy(m->last, values, sizeof(values));
    m->hasLast = 1;
    jintArray array = toJava(m->env, values);
    if (!array) {
        nucleus_jni_clear_exception(m->env);
        return;
    }
    (*m->env)->CallStaticVoidMethod(m->env, bridge, onState, m->generation, array);
    nucleus_jni_clear_exception(m->env);
    (*m->env)->DeleteLocalRef(m->env, array);
}

// Any thread: re-read the state on the running monitor's thread.
static void requestRefresh(void) {
    pthread_mutex_lock(&lock);
    Monitor *m = current;
    if (m) {
        CFRunLoopPerformBlock(m->loop, kCFRunLoopCommonModes, ^{
            @autoreleasepool { publish(m); }
        });
        CFRunLoopWakeUp(m->loop);
    }
    pthread_mutex_unlock(&lock);
}

static uint64_t sleepLead(void) { return mach_continuous_time() - mach_absolute_time(); }

static jlong ticksToMillis(uint64_t ticks) {
    static mach_timebase_info_data_t timebase;
    if (timebase.denom == 0) mach_timebase_info(&timebase);
    return (jlong)(ticks / 1000000ULL * timebase.numer / timebase.denom);
}

static void systemPowerCallback(void *refcon, io_service_t service, natural_t type, void *argument) {
    (void)service;
    Monitor *m = refcon;
    switch (type) {
    case kIOMessageCanSystemSleep:
        // Idle sleep asks first: never veto it.
        IOAllowPowerChange(m->rootPort, (long)argument);
        break;
    case kIOMessageSystemWillSleep: {
        m->suspendMark = sleepLead();
        m->hasSuspendMark = 1;
        jlong budget = atomic_load(&suspendInhibit) ? SUSPEND_BUDGET_MS : 0;
        // A stopped generation still answers, at once: an unanswered message holds the sleep.
        if (!atomic_load(&m->stopped)) {
            @autoreleasepool {
                (*m->env)->CallStaticVoidMethod(m->env, bridge, onSuspending, m->generation, budget);
                nucleus_jni_clear_exception(m->env);
            }
        }
        IOAllowPowerChange(m->rootPort, (long)argument);
        break;
    }
    case kIOMessageSystemHasPoweredOn: {
        jlong slept = -1;
        if (m->hasSuspendMark) {
            uint64_t now = sleepLead();
            slept = now >= m->suspendMark ? ticksToMillis(now - m->suspendMark) : 0;
        }
        m->hasSuspendMark = 0;
        if (!atomic_load(&m->stopped)) {
            (*m->env)->CallStaticVoidMethod(m->env, bridge, onEvent, m->generation, (jint)EVENT_RESUMED, slept);
            nucleus_jni_clear_exception(m->env);
            @autoreleasepool { publish(m); }
        }
        break;
    }
    default:
        break;
    }
}

static void powerSourceCallback(void *context) {
    Monitor *m = context;
    if (atomic_load(&m->stopped)) return;
    @autoreleasepool { publish(m); }
}

static void keepAlivePerform(void *info) { (void)info; }

static void addObserver(Monitor *m, NSNotificationCenter *center, NSString *name, void (^block)(NSNotification *)) {
    if (!center || m->observerCount >= (int)(sizeof(m->observers) / sizeof(m->observers[0]))) return;
    id token = [center addObserverForName:name object:nil queue:nil usingBlock:block];
    m->observers[m->observerCount] = CFBridgingRetain(token);
    m->centers[m->observerCount] = CFBridgingRetain(center);
    m->observerCount++;
}

// Main thread (NSWorkspace posts there): the session is ending. Holds the main thread while the
// handlers run, which is what makes loginwindow wait; handlers must not need the main thread.
static void willPowerOff(void) {
    pthread_mutex_lock(&lock);
    jlong generation = current && !atomic_load(&current->stopped) ? current->generation : 0;
    pthread_mutex_unlock(&lock);
    if (!generation) return;

    JNIEnv *env = NULL;
    int attached = 0;
    jint got = (*jvm)->GetEnv(jvm, (void **)&env, JNI_VERSION_1_6);
    if (got == JNI_EDETACHED) {
        JavaVMAttachArgs args = { JNI_VERSION_1_6, "nucleus-power-shutdown", NULL };
        if ((*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&env, &args) != JNI_OK) return;
        attached = 1;
    } else if (got != JNI_OK) {
        return;
    }
    jlong budget = atomic_load(&shutdownInhibit) ? SHUTDOWN_BUDGET_MS : 0;
    (*env)->CallStaticVoidMethod(env, bridge, onShuttingDown, generation, budget);
    nucleus_jni_clear_exception(env);
    if (attached) (*jvm)->DetachCurrentThread(jvm);
}

static void registerObservers(Monitor *m) {
    NSDistributedNotificationCenter *distributed = [NSDistributedNotificationCenter defaultCenter];
    addObserver(m, distributed, kScreenLocked, ^(NSNotification *note) {
        (void)note;
        atomic_store(&screenLocked, 1);
        requestRefresh();
    });
    addObserver(m, distributed, kScreenUnlocked, ^(NSNotification *note) {
        (void)note;
        atomic_store(&screenLocked, 0);
        requestRefresh();
    });

    NSNotificationCenter *local = [NSNotificationCenter defaultCenter];
    addObserver(m, local, NSProcessInfoThermalStateDidChangeNotification, ^(NSNotification *note) {
        (void)note;
        requestRefresh();
    });
    if (@available(macOS 12.0, *)) {
        addObserver(m, local, NSProcessInfoPowerStateDidChangeNotification, ^(NSNotification *note) {
            (void)note;
            requestRefresh();
        });
    }

    if (m->withAppKit) {
        NSNotificationCenter *workspace = workspaceCenter();
        addObserver(m, workspace, kScreensDidSleep, ^(NSNotification *note) {
            (void)note;
            atomic_store(&displayOn, 0);
            requestRefresh();
        });
        addObserver(m, workspace, kScreensDidWake, ^(NSNotification *note) {
            (void)note;
            atomic_store(&displayOn, 1);
            requestRefresh();
        });
        addObserver(m, workspace, kWillPowerOff, ^(NSNotification *note) {
            (void)note;
            willPowerOff();
        });
    }
}

static void teardown(Monitor *m) {
    @autoreleasepool {
        for (int i = 0; i < m->observerCount; i++) {
            NSNotificationCenter *center = CFBridgingRelease(m->centers[i]);
            id token = CFBridgingRelease(m->observers[i]);
            [center removeObserver:token];
        }
        m->observerCount = 0;
    }
    if (m->rootPort) {
        // Answer whatever the root domain already sent: a sleep message left unanswered holds
        // the machine for 30 s. The callbacks see [stopped] and only acknowledge.
        while (CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0, true) == kCFRunLoopRunHandledSource) {}
        IODeregisterForSystemPower(&m->notifier);
        IOServiceClose(m->rootPort);
        m->rootPort = 0;
    }
    if (m->notifyPort) {
        CFRunLoopRemoveSource(m->loop, IONotificationPortGetRunLoopSource(m->notifyPort), kCFRunLoopDefaultMode);
        IONotificationPortDestroy(m->notifyPort);
    }
    if (m->psSource) {
        CFRunLoopRemoveSource(m->loop, m->psSource, kCFRunLoopDefaultMode);
        CFRelease(m->psSource);
    }
    if (m->keepAlive) {
        CFRunLoopRemoveSource(m->loop, m->keepAlive, kCFRunLoopDefaultMode);
        CFRelease(m->keepAlive);
    }
}

static void *monitorThread(void *arg) {
    Monitor *m = arg;
    pthread_setname_np("nucleus-power-monitor");

    JavaVMAttachArgs args = { JNI_VERSION_1_6, "nucleus-power-monitor", NULL };
    if ((*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&m->env, &args) != JNI_OK) {
        m->startedOk = 0;
        dispatch_semaphore_signal(m->ready);
        return NULL;
    }

    m->loop = (CFRunLoopRef)CFRetain(CFRunLoopGetCurrent());

    // Keeps the loop from finishing at once when no other source could be added.
    CFRunLoopSourceContext keepAliveContext = { 0 };
    keepAliveContext.perform = keepAlivePerform;
    m->keepAlive = CFRunLoopSourceCreate(NULL, 0, &keepAliveContext);
    CFRunLoopAddSource(m->loop, m->keepAlive, kCFRunLoopDefaultMode);

    m->rootPort = IORegisterForSystemPower(m, &m->notifyPort, systemPowerCallback, &m->notifier);
    if (m->rootPort) {
        CFRunLoopAddSource(m->loop, IONotificationPortGetRunLoopSource(m->notifyPort), kCFRunLoopDefaultMode);
    } else {
        m->notifyPort = NULL;
    }

    m->psSource = IOPSNotificationCreateRunLoopSource(powerSourceCallback, m);
    if (m->psSource) CFRunLoopAddSource(m->loop, m->psSource, kCFRunLoopDefaultMode);

    @autoreleasepool {
        atomic_store(&screenLocked, readScreenLocked());
        atomic_store(&displayOn, readDisplayOn(m->withAppKit));
        registerObservers(m);
    }

    pthread_mutex_lock(&lock);
    current = m;
    pthread_mutex_unlock(&lock);
    m->startedOk = 1;
    dispatch_semaphore_signal(m->ready);

    @autoreleasepool { publish(m); }

    // The timeout bounds a missed wake-up; stop() also posts a block that stops the loop.
    while (!atomic_load(&m->stopped)) {
        @autoreleasepool {
            CFRunLoopRunInMode(kCFRunLoopDefaultMode, 1.0, false);
        }
    }

    teardown(m);
    CFRelease(m->loop);
    (*jvm)->DetachCurrentThread(jvm);
    free(m);
    return NULL;
}

JNIEXPORT jboolean JNICALL
Java_dev_nucleusframework_systeminfo_macos_NativeMacOsSystemInfoBridge_nativeStartPowerMonitor(
    JNIEnv *env, jclass clazz, jlong generation) {
    if (!resolveJni(env, clazz)) return JNI_FALSE;

    Monitor *m = calloc(1, sizeof(Monitor));
    if (!m) return JNI_FALSE;
    m->generation = generation;
    m->withAppKit = appKitRunning();
    m->ready = dispatch_semaphore_create(0);

    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    pthread_t thread;
    int created = pthread_create(&thread, &attr, monitorThread, m);
    pthread_attr_destroy(&attr);
    if (created != 0) {
        free(m);
        return JNI_FALSE;
    }

    // Only the setup is waited for (no Java callback runs before it signals).
    dispatch_semaphore_wait(m->ready, DISPATCH_TIME_FOREVER);
    if (!m->startedOk) {
        free(m);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_dev_nucleusframework_systeminfo_macos_NativeMacOsSystemInfoBridge_nativeStopPowerMonitor(
    JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    pthread_mutex_lock(&lock);
    Monitor *m = current;
    current = NULL;
    if (m) {
        // The thread frees [m] once it saw [stopped]: set it last, never touch [m] after.
        CFRunLoopPerformBlock(m->loop, kCFRunLoopCommonModes, ^{
            CFRunLoopStop(CFRunLoopGetCurrent());
        });
        CFRunLoopWakeUp(m->loop);
        atomic_store(&m->stopped, 1);
    }
    pthread_mutex_unlock(&lock);
}

JNIEXPORT void JNICALL
Java_dev_nucleusframework_systeminfo_macos_NativeMacOsSystemInfoBridge_nativeSetPowerInhibitors(
    JNIEnv *env, jclass clazz, jboolean suspend, jboolean shutdown) {
    (void)env;
    (void)clazz;
    // Nothing to hold: the IOKit handshake and the main thread are the delay. These only pick
    // whether that delay waits for the handlers.
    atomic_store(&suspendInhibit, suspend == JNI_TRUE);
    atomic_store(&shutdownInhibit, shutdown == JNI_TRUE);
}
