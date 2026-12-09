// Power state, sleep / wake events and before-suspend handlers on Windows.
//
// Sources, none of them a top-level window (a hidden top-level window answers
// WM_QUERYENDSESSION with TRUE and lets the Restart Manager end the process behind the app's
// back, breaking the #751 veto; see docs/internals/windows-session-end.md):
//   - PowerRegisterSuspendResumeNotification(DEVICE_NOTIFY_CALLBACK): PBT_APMSUSPEND runs the
//     before-suspend handlers (the callback's own duration is the delay, ~2 s at most),
//     PBT_APMRESUMEAUTOMATIC is the resume (PBT_APMRESUMESUSPEND would report it twice).
//   - PowerSettingRegisterNotification(DEVICE_NOTIFY_CALLBACK) for the power source, the console
//     display, the battery percentage, battery saver and Windows 11's Energy Saver. Each
//     registration delivers the current value at once.
//   - WTSRegisterSessionNotification(NOTIFY_FOR_THIS_SESSION) on a message-only window
//     (HWND_MESSAGE receives no broadcast) for lock / unlock.
// The end of the session stays with window-runtime's session-end path (onCloseRequest): a second
// answerer would break its veto, so no shutdown event is reported here.
//
// Lifecycle, shared with the other platforms (PowerMonitor.kt): every start is a generation. The
// callbacks get the generation itself as their context, never a pointer, and only touch the
// static state below: a callback that outlives its generation is dropped here and in Kotlin, and
// can never reach freed memory. Each generation owns one thread, which registers everything,
// pumps the message-only window and unregisters on its way out; stop only signals it and never
// waits (a handler closing its own registration stops the monitor from a callback).

#ifndef WINVER
#define WINVER 0x0A00
#endif
#ifndef _WIN32_WINNT
#define _WIN32_WINNT 0x0A00
#endif
#ifndef NTDDI_VERSION
#define NTDDI_VERSION 0x0A000000
#endif

#include "nucleus_system_info_common.h"
#include "../../../../../native-common/nucleus_jni.h"

#include <powrprof.h>
#include <powerbase.h>
#include <powersetting.h>
#include <wtsapi32.h>
#include "../jni/nucleus_system_info_jni.h"

// Codes mirrored in PowerMonitor.kt (POWER_SLOT_*, POWER_EVENT_*) and the PowerSource /
// PowerCapability ordinals.
#define SLOT_SOURCE 0
#define SLOT_BATTERY_LOW 1
#define SLOT_LOW_POWER 2
#define SLOT_LOCKED 3
#define SLOT_DISPLAY_ON 4
#define SLOT_THERMAL 5
#define SLOT_CAPABILITIES 6
#define SLOT_COUNT 7

#define EVENT_RESUMED 2

#define SOURCE_UNKNOWN 0
#define SOURCE_AC 1
#define SOURCE_BATTERY 2

#define CAP_SUSPEND_EVENTS (1 << 0)
#define CAP_SUSPEND_HANDLERS (1 << 1)
#define CAP_POWER_SOURCE (1 << 4)
#define CAP_BATTERY_LOW (1 << 5)
#define CAP_LOW_POWER_MODE (1 << 6)
#define CAP_SCREEN_LOCK (1 << 7)
#define CAP_DISPLAY_STATE (1 << 8)

// The suspend callback must return within about 2 s: the handlers get 1.5 s of it.
#define SUSPEND_BUDGET_MS 1500
// How long a start waits for the first values the registrations deliver, so the first state
// emitted is already complete.
#define INITIAL_VALUES_TIMEOUT_MS 500
// The scheme's low battery level when it cannot be read (Windows' own default).
#define DEFAULT_LOW_BATTERY_PERCENT 10

// Copies of the winnt.h GUIDs, so the build does not depend on the SDK's version
// (GUID_ENERGY_SAVER_STATUS is missing before the 26100 SDK). Prefixed: the 26100 SDK
// declares a type named ENERGY_SAVER_STATUS, and other bare names may follow.
static const GUID NUCLEUS_GUID_ACDC_POWER_SOURCE =
    { 0x5d3e9a59, 0xe9d5, 0x4b00, { 0xa6, 0xbd, 0xff, 0x34, 0xff, 0x51, 0x65, 0x48 } };
static const GUID NUCLEUS_GUID_CONSOLE_DISPLAY_STATE =
    { 0x6fe69556, 0x704a, 0x47a0, { 0x8f, 0x24, 0xc2, 0x8d, 0x93, 0x6f, 0xda, 0x47 } };
static const GUID NUCLEUS_GUID_BATTERY_PERCENTAGE_REMAINING =
    { 0xa7ad8041, 0xb45a, 0x4cae, { 0x87, 0xa3, 0xee, 0xcb, 0xb4, 0x68, 0xa9, 0xe1 } };
static const GUID NUCLEUS_GUID_POWER_SAVING_STATUS =
    { 0xe00958c0, 0xc213, 0x4ace, { 0xac, 0x77, 0xfe, 0xcc, 0xed, 0x2e, 0xee, 0xa5 } };
static const GUID NUCLEUS_GUID_ENERGY_SAVER_STATUS =
    { 0x550e8400, 0xe29b, 0x41d4, { 0xa7, 0x16, 0x44, 0x66, 0x55, 0x44, 0x00, 0x00 } };
// SUB_BATTERY / BATLEVELLOW of powercfg: the level at which Windows warns about the battery.
static const GUID NUCLEUS_GUID_BATTERY_SUBGROUP =
    { 0xe73a048d, 0xbf27, 0x4f12, { 0x97, 0x31, 0x8b, 0x20, 0x76, 0xe8, 0x89, 0x1f } };
static const GUID NUCLEUS_GUID_BATTERY_LEVEL_LOW =
    { 0x8183ba9a, 0xe910, 0x48da, { 0x87, 0x69, 0x14, 0xae, 0x6d, 0xc1, 0x17, 0x0a } };

enum { SETTING_SOURCE, SETTING_DISPLAY, SETTING_BATTERY, SETTING_SAVER, SETTING_ENERGY_SAVER, SETTING_COUNT };

static const GUID *const SETTINGS[SETTING_COUNT] = {
    &NUCLEUS_GUID_ACDC_POWER_SOURCE, &NUCLEUS_GUID_CONSOLE_DISPLAY_STATE, &NUCLEUS_GUID_BATTERY_PERCENTAGE_REMAINING,
    &NUCLEUS_GUID_POWER_SAVING_STATUS, &NUCLEUS_GUID_ENERGY_SAVER_STATUS,
};

// Raw values as the OS reports them; -1 is unknown.
typedef struct {
    int source;       // PowerSource ordinal
    int has_battery;
    int percent;
    int saver;        // battery saver, 0 / 1
    int energy_saver; // Energy Saver level, 0 off / 1 standard / 2 high savings
    int locked;
    int display;
    int caps;
} PowerValues;

static const PowerValues UNKNOWN_VALUES = { SOURCE_UNKNOWN, -1, -1, -1, -1, -1, -1, 0 };

// ---------------------------------------------------------------------------
// Reads shared by the one-shot query and the monitor
// ---------------------------------------------------------------------------

static int low_battery_percent(void) {
    GUID *scheme = NULL;
    DWORD level = DEFAULT_LOW_BATTERY_PERCENT;
    if (PowerGetActiveScheme(NULL, &scheme) == ERROR_SUCCESS && scheme) {
        DWORD value = 0;
        if (PowerReadDCValueIndex(NULL, scheme, &NUCLEUS_GUID_BATTERY_SUBGROUP, &NUCLEUS_GUID_BATTERY_LEVEL_LOW, &value) == ERROR_SUCCESS)
            level = value;
        LocalFree(scheme);
    }
    return (int)level;
}

static int has_system_battery(void) {
    SYSTEM_POWER_CAPABILITIES caps;
    if (GetPwrCapabilities(&caps)) return caps.SystemBatteriesPresent ? 1 : 0;
    SYSTEM_POWER_STATUS status;
    if (!GetSystemPowerStatus(&status) || status.BatteryFlag == 255) return -1;
    return status.BatteryFlag == 128 ? 0 : 1;
}

// WTS_SESSIONSTATE_LOCK / UNLOCK of this session; -1 when unknown.
static int session_locked(void) {
    WTSINFOEXW *info = NULL;
    DWORD bytes = 0;
    int locked = -1;
    if (WTSQuerySessionInformationW(WTS_CURRENT_SERVER_HANDLE, WTS_CURRENT_SESSION, WTSSessionInfoEx,
                                    (LPWSTR *)&info, &bytes) && info) {
        if (bytes >= sizeof(WTSINFOEXW) && info->Level == 1) {
            LONG flags = info->Data.WTSInfoExLevel1.SessionFlags;
            if (flags == WTS_SESSIONSTATE_LOCK) locked = 1;
            else if (flags == WTS_SESSIONSTATE_UNLOCK) locked = 0;
        }
        WTSFreeMemory(info);
    }
    return locked;
}

// Everything readable without a registration. The display state is not: it stays unknown.
static void query_values(PowerValues *out) {
    PowerValues v = UNKNOWN_VALUES;
    v.has_battery = has_system_battery();
    SYSTEM_POWER_STATUS status;
    if (GetSystemPowerStatus(&status)) {
        if (status.ACLineStatus == 1) v.source = SOURCE_AC;
        else if (status.ACLineStatus == 0) v.source = SOURCE_BATTERY;
        if (status.BatteryLifePercent <= 100) v.percent = status.BatteryLifePercent;
        // SystemStatusFlag is battery saver (Energy Saver on Windows 11).
        v.saver = status.SystemStatusFlag ? 1 : 0;
    }
    // A machine without a battery runs on mains power.
    if (v.source == SOURCE_UNKNOWN && v.has_battery == 0) v.source = SOURCE_AC;
    v.locked = session_locked();
    *out = v;
}

static int battery_low(const PowerValues *v) {
    if (v->has_battery == 0) return 0;
    if (v->source == SOURCE_AC) return 0;
    if (v->source == SOURCE_UNKNOWN || v->percent < 0) return -1;
    return v->percent <= low_battery_percent() ? 1 : 0;
}

static void to_slots(const PowerValues *v, jint slots[SLOT_COUNT]) {
    slots[SLOT_SOURCE] = v->source;
    slots[SLOT_BATTERY_LOW] = battery_low(v);
    if (v->saver < 0 && v->energy_saver < 0) slots[SLOT_LOW_POWER] = -1;
    else slots[SLOT_LOW_POWER] = (v->saver == 1 || v->energy_saver >= 1) ? 1 : 0;
    slots[SLOT_LOCKED] = v->locked;
    slots[SLOT_DISPLAY_ON] = v->display;
    slots[SLOT_THERMAL] = -1;
    slots[SLOT_CAPABILITIES] = v->caps;
}

static jintArray to_java(JNIEnv *env, const jint slots[SLOT_COUNT]) {
    jintArray result = (*env)->NewIntArray(env, SLOT_COUNT);
    if (result) (*env)->SetIntArrayRegion(env, result, 0, SLOT_COUNT, slots);
    return result;
}

JNIEXPORT jintArray JNICALL
Java_dev_nucleusframework_systeminfo_windows_NativeWindowsSystemInfoBridge_nativeQueryPower(
    JNIEnv *env, jclass clazz) {
    (void)clazz;
    PowerValues v;
    query_values(&v);
    v.caps = CAP_SUSPEND_EVENTS | CAP_SUSPEND_HANDLERS;
    if (v.source != SOURCE_UNKNOWN) v.caps |= CAP_POWER_SOURCE;
    if (battery_low(&v) >= 0) v.caps |= CAP_BATTERY_LOW;
    if (v.saver >= 0) v.caps |= CAP_LOW_POWER_MODE;
    if (v.locked >= 0) v.caps |= CAP_SCREEN_LOCK;
    jint slots[SLOT_COUNT];
    to_slots(&v, slots);
    return to_java(env, slots);
}

// ---------------------------------------------------------------------------
// Monitor: static state, shared by every generation's callbacks
// ---------------------------------------------------------------------------

static JavaVM *jvm;
static jclass bridge;            // global ref, kept for the life of the library
static jmethodID on_state;       // static void onPowerState(long, int[])
static jmethodID on_event;       // static void onPowerEvent(long, int, long)
static jmethodID on_suspending;  // static void onPowerSuspending(long, long)

// Taken around every call to onPowerState, so two racing callbacks publish in the order they
// read the state. Reentrant, and never held with [lock]: a collector running inline may stop the
// monitor from inside the call.
static CRITICAL_SECTION publish_lock;

// Everything below is guarded by [lock]; [changed] wakes a start waiting for the first values.
static SRWLOCK lock = SRWLOCK_INIT;
static CONDITION_VARIABLE changed = CONDITION_VARIABLE_INIT;
static jlong generation;         // 0 when stopped
static PowerValues values;
static int delivered;            // bit per SETTING_* that delivered a value
static int publishing;           // set once the start published the first state
static jint last[SLOT_COUNT];
static int has_last;
static int has_suspend_mark;
static ULONGLONG suspend_mark;   // sleep_bias() when the machine went to sleep

// Calls into Java from any thread: attached for the duration of the call when not already.
static JNIEnv *attach(int *attached) {
    JNIEnv *env = NULL;
    *attached = 0;
    jint rc = (*jvm)->GetEnv(jvm, (void **)&env, JNI_VERSION_1_6);
    if (rc == JNI_EDETACHED) {
        JavaVMAttachArgs args = { JNI_VERSION_1_6, "nucleus-power-callback", NULL };
        if ((*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&env, &args) != JNI_OK) return NULL;
        *attached = 1;
    } else if (rc != JNI_OK) {
        return NULL;
    }
    return env;
}

static void detach(int attached) {
    if (attached) (*jvm)->DetachCurrentThread(jvm);
}

// Calls back with generation [gen]'s state when it changed. Never under [lock].
static void publish(JNIEnv *env, jlong gen) {
    if (!env) return;
    EnterCriticalSection(&publish_lock);
    jint slots[SLOT_COUNT];
    int send = 0;
    AcquireSRWLockExclusive(&lock);
    if (gen == generation && publishing) {
        to_slots(&values, slots);
        if (!has_last || memcmp(slots, last, sizeof(slots)) != 0) {
            memcpy(last, slots, sizeof(slots));
            has_last = 1;
            send = 1;
        }
    }
    ReleaseSRWLockExclusive(&lock);
    if (send) {
        jintArray array = to_java(env, slots);
        if (array) {
            (*env)->CallStaticVoidMethod(env, bridge, on_state, gen, array);
            (*env)->DeleteLocalRef(env, array);
        }
        nucleus_jni_clear_exception(env);
    }
    LeaveCriticalSection(&publish_lock);
}

// Time the machine spent asleep so far, in 100 ns units: the interrupt time counts it, the
// unbiased interrupt time does not. QueryInterruptTime is Windows 10+, hence the lookup.
typedef VOID (WINAPI *QueryInterruptTimeFn)(PULONGLONG);

static ULONGLONG sleep_bias(void) {
    static QueryInterruptTimeFn query_interrupt_time;
    static int resolved;
    if (!resolved) {
        HMODULE kernelbase = GetModuleHandleW(L"kernelbase.dll");
        if (kernelbase)
            query_interrupt_time = (QueryInterruptTimeFn)(void *)GetProcAddress(kernelbase, "QueryInterruptTime");
        resolved = 1;
    }
    ULONGLONG interrupt = 0, unbiased = 0;
    if (query_interrupt_time) query_interrupt_time(&interrupt);
    else interrupt = GetTickCount64() * 10000ULL; // also counts sleep, at tick resolution
    QueryUnbiasedInterruptTime(&unbiased);
    return interrupt > unbiased ? interrupt - unbiased : 0;
}

static void apply_setting(const GUID *setting, DWORD value) {
    if (IsEqualGUID(setting, &NUCLEUS_GUID_ACDC_POWER_SOURCE)) {
        // PoAc, PoDc, PoHot (a UPS): the last two run on a battery.
        values.source = value == 0 ? SOURCE_AC : SOURCE_BATTERY;
        delivered |= 1 << SETTING_SOURCE;
    } else if (IsEqualGUID(setting, &NUCLEUS_GUID_CONSOLE_DISPLAY_STATE)) {
        // 0 off, 1 on, 2 dimmed (still on).
        values.display = value == 0 ? 0 : 1;
        delivered |= 1 << SETTING_DISPLAY;
    } else if (IsEqualGUID(setting, &NUCLEUS_GUID_BATTERY_PERCENTAGE_REMAINING)) {
        values.percent = value <= 100 ? (int)value : -1;
        delivered |= 1 << SETTING_BATTERY;
    } else if (IsEqualGUID(setting, &NUCLEUS_GUID_POWER_SAVING_STATUS)) {
        values.saver = value ? 1 : 0;
        delivered |= 1 << SETTING_SAVER;
    } else if (IsEqualGUID(setting, &NUCLEUS_GUID_ENERGY_SAVER_STATUS)) {
        values.energy_saver = (int)value;
        delivered |= 1 << SETTING_ENERGY_SAVER;
    }
}

// System pool thread. The context is the generation that registered it.
static ULONG CALLBACK on_power_setting(PVOID context, ULONG type, PVOID setting) {
    jlong gen = (jlong)(LONG_PTR)context;
    POWERBROADCAST_SETTING *broadcast = (POWERBROADCAST_SETTING *)setting;
    if (type != PBT_POWERSETTINGCHANGE || !broadcast || broadcast->DataLength < sizeof(DWORD))
        return ERROR_SUCCESS;
    DWORD value = *(DWORD *)broadcast->Data;

    int attached = 0;
    JNIEnv *env = attach(&attached);
    AcquireSRWLockExclusive(&lock);
    if (gen == generation) {
        apply_setting(&broadcast->PowerSetting, value);
        WakeAllConditionVariable(&changed);
    }
    ReleaseSRWLockExclusive(&lock);
    publish(env, gen);
    detach(attached);
    return ERROR_SUCCESS;
}

// System pool thread. PBT_APMSUSPEND waits for the handlers: returning lets the machine sleep.
static ULONG CALLBACK on_suspend_resume(PVOID context, ULONG type, PVOID setting) {
    (void)setting;
    jlong gen = (jlong)(LONG_PTR)context;
    if (type != PBT_APMSUSPEND && type != PBT_APMRESUMEAUTOMATIC) return ERROR_SUCCESS;

    jlong slept = -1;
    AcquireSRWLockExclusive(&lock);
    int current = gen == generation;
    if (current && type == PBT_APMSUSPEND) {
        suspend_mark = sleep_bias();
        has_suspend_mark = 1;
    } else if (current) {
        if (has_suspend_mark) {
            ULONGLONG now = sleep_bias();
            slept = now > suspend_mark ? (jlong)((now - suspend_mark) / 10000ULL) : 0;
        }
        has_suspend_mark = 0;
    }
    ReleaseSRWLockExclusive(&lock);
    if (!current) return ERROR_SUCCESS;

    int attached = 0;
    JNIEnv *env = attach(&attached);
    if (env) {
        if (type == PBT_APMSUSPEND)
            (*env)->CallStaticVoidMethod(env, bridge, on_suspending, gen, (jlong)SUSPEND_BUDGET_MS);
        else
            (*env)->CallStaticVoidMethod(env, bridge, on_event, gen, (jint)EVENT_RESUMED, slept);
        nucleus_jni_clear_exception(env);
    }
    detach(attached);
    return ERROR_SUCCESS;
}

// ---------------------------------------------------------------------------
// Monitor: one thread per generation
// ---------------------------------------------------------------------------

typedef struct {
    jlong generation;
    HANDLE thread;
    HANDLE ready;   // set once the thread registered (or failed to)
    HANDLE stop;    // set by nativeStopPowerMonitor
    int started;    // written before ready is set

    // Only touched on the monitor thread.
    JNIEnv *env;
    HWND window;
    int session_registered;
    DEVICE_NOTIFY_SUBSCRIBE_PARAMETERS suspend_params;
    DEVICE_NOTIFY_SUBSCRIBE_PARAMETERS setting_params;
    HPOWERNOTIFY suspend_registration;
    HPOWERNOTIFY setting_registrations[SETTING_COUNT];
} Monitor;

static Monitor *monitor;          // start / stop are serialized by PowerMonitor
static const wchar_t WINDOW_CLASS[] = L"NucleusPowerMonitor";

static LRESULT CALLBACK window_proc(HWND window, UINT message, WPARAM wparam, LPARAM lparam) {
    if (message == WM_WTSSESSION_CHANGE && (wparam == WTS_SESSION_LOCK || wparam == WTS_SESSION_UNLOCK)) {
        Monitor *m = (Monitor *)GetWindowLongPtrW(window, GWLP_USERDATA);
        if (m) {
            AcquireSRWLockExclusive(&lock);
            if (m->generation == generation) values.locked = wparam == WTS_SESSION_LOCK ? 1 : 0;
            ReleaseSRWLockExclusive(&lock);
            publish(m->env, m->generation);
        }
        return 0;
    }
    return DefWindowProcW(window, message, wparam, lparam);
}

static int register_window_class(HINSTANCE instance) {
    WNDCLASSEXW wc = { 0 };
    wc.cbSize = sizeof(wc);
    wc.lpfnWndProc = window_proc;
    wc.hInstance = instance;
    wc.lpszClassName = WINDOW_CLASS;
    return RegisterClassExW(&wc) != 0 || GetLastError() == ERROR_CLASS_ALREADY_EXISTS;
}

// Registers every source and settles the first state, published once the starter is released;
// returns 0 when nothing can be watched.
static int open_monitor(Monitor *m) {
    HINSTANCE instance = NULL;
    GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                       (LPCWSTR)(void *)window_proc, &instance);
    int caps = 0;

    // Message-only: never a top-level window (see the top of the file).
    if (register_window_class(instance))
        m->window = CreateWindowExW(0, WINDOW_CLASS, L"", 0, 0, 0, 0, 0, HWND_MESSAGE, NULL, instance, NULL);
    if (m->window) {
        SetWindowLongPtrW(m->window, GWLP_USERDATA, (LONG_PTR)m);
        m->session_registered = WTSRegisterSessionNotification(m->window, NOTIFY_FOR_THIS_SESSION);
    }

    m->suspend_params.Callback = on_suspend_resume;
    m->suspend_params.Context = (PVOID)(LONG_PTR)m->generation;
    if (PowerRegisterSuspendResumeNotification(DEVICE_NOTIFY_CALLBACK, &m->suspend_params,
                                               &m->suspend_registration) == ERROR_SUCCESS)
        caps |= CAP_SUSPEND_EVENTS | CAP_SUSPEND_HANDLERS;
    else
        m->suspend_registration = NULL;

    m->setting_params.Callback = on_power_setting;
    m->setting_params.Context = (PVOID)(LONG_PTR)m->generation;
    int registered = 0;
    for (int i = 0; i < SETTING_COUNT; i++) {
        if (PowerSettingRegisterNotification(SETTINGS[i], DEVICE_NOTIFY_CALLBACK, &m->setting_params,
                                             &m->setting_registrations[i]) == ERROR_SUCCESS)
            registered |= 1 << i;
        else
            m->setting_registrations[i] = NULL;
    }

    // Read after registering: a change in between arrives later as a callback (or a queued
    // WM_WTSSESSION_CHANGE) and wins. Only what no registration delivered yet is filled in.
    PowerValues read;
    query_values(&read);
    int has_battery = read.has_battery;

    if (registered & (1 << SETTING_SOURCE)) caps |= CAP_POWER_SOURCE;
    if ((registered & (1 << SETTING_BATTERY)) || has_battery == 0) caps |= CAP_BATTERY_LOW;
    if (registered & ((1 << SETTING_SAVER) | (1 << SETTING_ENERGY_SAVER))) caps |= CAP_LOW_POWER_MODE;
    if (m->session_registered && read.locked >= 0) caps |= CAP_SCREEN_LOCK;
    if (registered & (1 << SETTING_DISPLAY)) caps |= CAP_DISPLAY_STATE;

    // Each registration delivers its current value at once, from a pool thread: wait for them so
    // the first state is complete. The battery percentage is only awaited when there is a battery.
    int awaited = registered & ~(1 << SETTING_BATTERY);
    if (has_battery == 1) awaited |= registered & (1 << SETTING_BATTERY);
    ULONGLONG deadline = GetTickCount64() + INITIAL_VALUES_TIMEOUT_MS;

    AcquireSRWLockExclusive(&lock);
    if (m->generation == generation) {
        values.has_battery = has_battery;
        if (!(delivered & (1 << SETTING_SOURCE))) values.source = read.source;
        if (!(delivered & (1 << SETTING_BATTERY))) values.percent = read.percent;
        if (!(delivered & ((1 << SETTING_SAVER) | (1 << SETTING_ENERGY_SAVER)))) values.saver = read.saver;
        values.locked = m->session_registered ? read.locked : -1;
        while ((delivered & awaited) != awaited && m->generation == generation) {
            ULONGLONG now = GetTickCount64();
            if (now >= deadline) break;
            SleepConditionVariableSRW(&changed, &lock, (DWORD)(deadline - now), 0);
        }
        if (!(delivered & (1 << SETTING_SOURCE)) && values.source == SOURCE_UNKNOWN && has_battery == 0)
            values.source = SOURCE_AC;
        values.caps = caps;
        publishing = 1;
    }
    ReleaseSRWLockExclusive(&lock);
    return caps != 0;
}

// Unregistering may wait for a callback in progress (a suspend running its handlers): fine
// here, nobody waits for this thread.
static void close_monitor(Monitor *m) {
    if (m->suspend_registration) PowerUnregisterSuspendResumeNotification(m->suspend_registration);
    for (int i = 0; i < SETTING_COUNT; i++) {
        if (m->setting_registrations[i]) PowerSettingUnregisterNotification(m->setting_registrations[i]);
    }
    if (m->session_registered) WTSUnRegisterSessionNotification(m->window);
    if (m->window) DestroyWindow(m->window);
}

static void free_monitor(Monitor *m) {
    if (m->thread) CloseHandle(m->thread);
    if (m->ready) CloseHandle(m->ready);
    if (m->stop) CloseHandle(m->stop);
    free(m);
}

static DWORD WINAPI monitor_thread(LPVOID arg) {
    Monitor *m = (Monitor *)arg;

    // Named like the other platforms' monitor threads, which the tests count.
    JavaVMAttachArgs args = { JNI_VERSION_1_6, "nucleus-power-monitor", NULL };
    if ((*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&m->env, &args) != JNI_OK) {
        SetEvent(m->ready);
        return 0;
    }
    m->started = open_monitor(m);
    int started = m->started;
    SetEvent(m->ready);
    // After the starter is released: it holds PowerMonitor's lock, which a collector running
    // inline in this call may need.
    if (started) publish(m->env, m->generation);
    if (!started) {
        // The starter joins this thread and frees the monitor.
        close_monitor(m);
        (*jvm)->DetachCurrentThread(jvm);
        return 0;
    }

    for (;;) {
        DWORD woken = MsgWaitForMultipleObjectsEx(1, &m->stop, INFINITE, QS_ALLINPUT, MWMO_INPUTAVAILABLE);
        if (woken == WAIT_OBJECT_0) break;
        if (woken != WAIT_OBJECT_0 + 1) {
            // The wait failed: only the stop event may end this thread, which owns the monitor.
            WaitForSingleObject(m->stop, INFINITE);
            break;
        }
        MSG msg;
        while (PeekMessageW(&msg, NULL, 0, 0, PM_REMOVE)) {
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
    }

    close_monitor(m);
    (*jvm)->DetachCurrentThread(jvm);
    free_monitor(m);
    return 0;
}

// Once, before the first generation: start / stop are serialized and nothing publishes before.
static int init_bridge(JNIEnv *env, jclass clazz) {
    static int publish_lock_ready;
    if (bridge) return 1;
    if (!publish_lock_ready) {
        InitializeCriticalSection(&publish_lock);
        publish_lock_ready = 1;
    }
    if ((*env)->GetJavaVM(env, &jvm) != JNI_OK) return 0;
    on_state = (*env)->GetStaticMethodID(env, clazz, "onPowerState", "(J[I)V");
    on_event = on_state ? (*env)->GetStaticMethodID(env, clazz, "onPowerEvent", "(JIJ)V") : NULL;
    on_suspending = on_event ? (*env)->GetStaticMethodID(env, clazz, "onPowerSuspending", "(JJ)V") : NULL;
    if (!on_suspending) {
        nucleus_jni_clear_exception(env);
        return 0;
    }
    bridge = (*env)->NewGlobalRef(env, clazz);
    return bridge != NULL;
}

static void reset_generation(jlong gen) {
    AcquireSRWLockExclusive(&lock);
    generation = gen;
    values = UNKNOWN_VALUES;
    delivered = 0;
    publishing = 0;
    has_last = 0;
    has_suspend_mark = 0;
    // Wakes a start of an older generation still waiting for its first values.
    WakeAllConditionVariable(&changed);
    ReleaseSRWLockExclusive(&lock);
}

JNIEXPORT jboolean JNICALL
Java_dev_nucleusframework_systeminfo_windows_NativeWindowsSystemInfoBridge_nativeStartPowerMonitor(
    JNIEnv *env, jclass clazz, jlong gen) {
    if (!init_bridge(env, clazz)) return JNI_FALSE;

    Monitor *m = calloc(1, sizeof(Monitor));
    if (!m) return JNI_FALSE;
    m->generation = gen;
    reset_generation(gen);
    m->ready = CreateEventW(NULL, TRUE, FALSE, NULL);
    m->stop = CreateEventW(NULL, TRUE, FALSE, NULL);
    m->thread = m->ready && m->stop ? CreateThread(NULL, 0, monitor_thread, m, 0, NULL) : NULL;
    if (!m->thread) {
        reset_generation(0);
        free_monitor(m);
        return JNI_FALSE;
    }

    // Bounded: the thread only registers and waits INITIAL_VALUES_TIMEOUT_MS at most.
    WaitForSingleObject(m->ready, INFINITE);
    if (!m->started) {
        reset_generation(0);
        WaitForSingleObject(m->thread, INFINITE);
        free_monitor(m);
        return JNI_FALSE;
    }
    // From here on the thread owns the monitor and frees it once stopped.
    CloseHandle(m->thread);
    m->thread = NULL;
    monitor = m;
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_dev_nucleusframework_systeminfo_windows_NativeWindowsSystemInfoBridge_nativeStopPowerMonitor(
    JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    Monitor *m = monitor;
    if (!m) return;
    monitor = NULL;
    // Callbacks of this generation are dropped from now on; the thread unregisters on its own.
    reset_generation(0);
    // Never waits: the thread frees the monitor (and this event) once it saw it.
    SetEvent(m->stop);
}
