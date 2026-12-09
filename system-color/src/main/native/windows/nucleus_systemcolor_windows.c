/**
 * JNI bridge for Windows system color detection.
 *
 * Uses RegNotifyChangeKeyValue to watch the DWM accent color registry key
 * and SystemParametersInfoW for high contrast detection. The accent palette
 * (AccentDark3..AccentLight3) is read through WinRT UISettings.GetColorValue
 * and re-read whenever the DWM or Explorer\Accent key changes.
 * Notifies Kotlin via JNI callbacks (event-driven, no polling).
 *
 * Linked libraries: kernel32.lib user32.lib advapi32.lib runtimeobject.lib
 */

#include <jni.h>
#include "../jni/nucleus_system_color_jni.h"
#include "../../../../../native-common/nucleus_jni.h"
#include <windows.h>
#include <roapi.h>
#include <winstring.h>

/* ------------------------------------------------------------------ */
/*  /NODEFAULTLIB support                                              */
/* ------------------------------------------------------------------ */
int _fltused = 0;

#pragma function(memset)
void *memset(void *dest, int c, size_t count) {
    unsigned char *p = (unsigned char *)dest;
    while (count--) *p++ = (unsigned char)c;
    return dest;
}

/* ------------------------------------------------------------------ */
/*  Constants                                                          */
/* ------------------------------------------------------------------ */
#define DWM_KEY L"SOFTWARE\\Microsoft\\Windows\\DWM"
#define A11Y_KEY L"SOFTWARE\\Microsoft\\Accessibility"
#define ACCENT_KEY L"SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Explorer\\Accent"
#define UISETTINGS_CLASS L"Windows.UI.ViewManagement.UISettings"
#define BYTE_MASK 0xFF

/* UIColorType: AccentDark3 = 2, ..., Accent = 5, ..., AccentLight3 = 8 (contiguous). */
#define UI_COLOR_ACCENT_DARK3 2
#define PALETTE_SIZE 7

/* ------------------------------------------------------------------ */
/*  Global state                                                       */
/* ------------------------------------------------------------------ */
static JavaVM *g_jvm = NULL;
static HANDLE g_watchThread = NULL;
static volatile LONG g_stopFlag = 0;
static HANDLE g_stopEvent = NULL;

BOOL WINAPI DllMain(HINSTANCE hinstDLL, DWORD fdwReason, LPVOID lpvReserved) {
    (void)hinstDLL; (void)lpvReserved;
    if (fdwReason == DLL_PROCESS_ATTACH) {
        DisableThreadLibraryCalls(hinstDLL);
    }
    return TRUE;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_jvm = vm;
    return JNI_VERSION_1_8;
}

/* ------------------------------------------------------------------ */
/*  Registry helpers                                                   */
/* ------------------------------------------------------------------ */

/**
 * Reads the AccentColor DWORD from HKCU\SOFTWARE\Microsoft\Windows\DWM.
 * Returns TRUE on success, fills r/g/b (0-255).
 */
static BOOL readAccentColor(int *r, int *g, int *b) {
    HKEY hKey;
    if (RegOpenKeyExW(HKEY_CURRENT_USER, DWM_KEY, 0, KEY_READ, &hKey) != ERROR_SUCCESS)
        return FALSE;

    DWORD value = 0;
    DWORD size = sizeof(value);
    DWORD type = 0;
    LONG result = RegQueryValueExW(hKey, L"AccentColor", NULL, &type, (LPBYTE)&value, &size);
    RegCloseKey(hKey);

    if (result != ERROR_SUCCESS || type != REG_DWORD)
        return FALSE;

    /* AccentColor is stored as AABBGGRR */
    *r = (int)(value & BYTE_MASK);
    *g = (int)((value >> 8) & BYTE_MASK);
    *b = (int)((value >> 16) & BYTE_MASK);
    return TRUE;
}

/**
 * Checks high contrast mode using SystemParametersInfoW.
 */
static BOOL isHighContrast(void) {
    HIGHCONTRASTW hc;
    hc.cbSize = sizeof(hc);
    if (SystemParametersInfoW(SPI_GETHIGHCONTRAST, sizeof(hc), &hc, 0)) {
        return (hc.dwFlags & HCF_HIGHCONTRASTON) != 0;
    }
    return FALSE;
}

/* ------------------------------------------------------------------ */
/*  Accent palette (WinRT UISettings)                                  */
/* ------------------------------------------------------------------ */

/* Windows.UI.Color: ARGB bytes in this order. */
typedef struct {
    BYTE A;
    BYTE R;
    BYTE G;
    BYTE B;
} WinRtColor;

/* Minimal C view of Windows.UI.ViewManagement.IUISettings3 (only GetColorValue is used). */
typedef struct UISettings3 UISettings3;
typedef struct {
    HRESULT (STDMETHODCALLTYPE *QueryInterface)(UISettings3 *self, REFIID riid, void **out);
    ULONG (STDMETHODCALLTYPE *AddRef)(UISettings3 *self);
    ULONG (STDMETHODCALLTYPE *Release)(UISettings3 *self);
    HRESULT (STDMETHODCALLTYPE *GetIids)(UISettings3 *self, ULONG *count, IID **iids);
    HRESULT (STDMETHODCALLTYPE *GetRuntimeClassName)(UISettings3 *self, HSTRING *name);
    HRESULT (STDMETHODCALLTYPE *GetTrustLevel)(UISettings3 *self, int *level);
    HRESULT (STDMETHODCALLTYPE *GetColorValue)(UISettings3 *self, int colorType, WinRtColor *value);
} UISettings3Vtbl;
struct UISettings3 {
    const UISettings3Vtbl *lpVtbl;
};

/* {03021BE4-5254-4781-8194-5168F7D06D7B} */
static const IID IID_UISettings3 =
    { 0x03021BE4, 0x5254, 0x4781, { 0x81, 0x94, 0x51, 0x68, 0xF7, 0xD0, 0x6D, 0x7B } };

static UINT32 wideLength(const WCHAR *s) {
    UINT32 n = 0;
    while (s[n]) n++;
    return n;
}

/**
 * Reads the shell-generated accent palette, darkest first:
 * AccentDark3, AccentDark2, AccentDark1, Accent, AccentLight1, AccentLight2, AccentLight3,
 * each packed as 0xAARRGGBB. Returns TRUE on success.
 * Safe on any thread: joins the MTA when the thread has no apartment and leaves it
 * afterwards; an STA thread is used as is (UISettings is agile).
 */
static BOOL readAccentPalette(jint out[PALETTE_SIZE]) {
    HRESULT initHr = RoInitialize(RO_INIT_MULTITHREADED);
    BOOL mustUninit = SUCCEEDED(initHr);
    if (FAILED(initHr) && initHr != RPC_E_CHANGED_MODE) return FALSE;

    BOOL ok = FALSE;
    HSTRING_HEADER header;
    HSTRING className = NULL;
    IInspectable *inspectable = NULL;
    UISettings3 *settings = NULL;

    if (SUCCEEDED(WindowsCreateStringReference(UISETTINGS_CLASS, wideLength(UISETTINGS_CLASS),
            &header, &className))
        && SUCCEEDED(RoActivateInstance(className, &inspectable))
        && SUCCEEDED(inspectable->lpVtbl->QueryInterface(inspectable, &IID_UISettings3,
            (void **)&settings))) {
        ok = TRUE;
        for (int i = 0; i < PALETTE_SIZE; i++) {
            WinRtColor c;
            c.A = 0; c.R = 0; c.G = 0; c.B = 0;
            if (FAILED(settings->lpVtbl->GetColorValue(settings, UI_COLOR_ACCENT_DARK3 + i, &c))) {
                ok = FALSE;
                break;
            }
            out[i] = (jint)(((DWORD)c.A << 24) | ((DWORD)c.R << 16) | ((DWORD)c.G << 8) | (DWORD)c.B);
        }
    }

    if (settings) settings->lpVtbl->Release(settings);
    if (inspectable) inspectable->lpVtbl->Release(inspectable);
    if (mustUninit) RoUninitialize();
    return ok;
}

static BOOL samePalette(const jint *a, const jint *b) {
    for (int i = 0; i < PALETTE_SIZE; i++) {
        if (a[i] != b[i]) return FALSE;
    }
    return TRUE;
}

/* ------------------------------------------------------------------ */
/*  JNI callback helpers                                               */
/* ------------------------------------------------------------------ */

static void notifyAccentColorChanged(int r, int g, int b) {
    if (g_jvm == NULL) return;

    JNIEnv *env = NULL;
    jint attached = (*g_jvm)->GetEnv(g_jvm, (void **)&env, JNI_VERSION_1_8);
    BOOL didAttach = FALSE;
    if (attached == JNI_EDETACHED) {
        if ((*g_jvm)->AttachCurrentThreadAsDaemon(g_jvm, (void **)&env, NULL) != JNI_OK) return;
        didAttach = TRUE;
    } else if (attached != JNI_OK) {
        return;
    }

    jclass bridgeClass = (*env)->FindClass(env,
        "dev/nucleusframework/systemcolor/windows/NativeWindowsSystemColorBridge");
    if (bridgeClass != NULL) {
        jmethodID method = (*env)->GetStaticMethodID(env,
            bridgeClass, "onAccentColorChanged", "(III)V");
        if (method != NULL) {
            (*env)->CallStaticVoidMethod(env, bridgeClass, method,
                (jint)r, (jint)g, (jint)b);
        }
    }

    nucleus_jni_clear_exception(env);
    if (didAttach) {
        (*g_jvm)->DetachCurrentThread(g_jvm);
    }
}

static void notifyHighContrastChanged(BOOL isHigh) {
    if (g_jvm == NULL) return;

    JNIEnv *env = NULL;
    jint attached = (*g_jvm)->GetEnv(g_jvm, (void **)&env, JNI_VERSION_1_8);
    BOOL didAttach = FALSE;
    if (attached == JNI_EDETACHED) {
        if ((*g_jvm)->AttachCurrentThreadAsDaemon(g_jvm, (void **)&env, NULL) != JNI_OK) return;
        didAttach = TRUE;
    } else if (attached != JNI_OK) {
        return;
    }

    jclass bridgeClass = (*env)->FindClass(env,
        "dev/nucleusframework/systemcolor/windows/NativeWindowsSystemColorBridge");
    if (bridgeClass != NULL) {
        jmethodID method = (*env)->GetStaticMethodID(env,
            bridgeClass, "onHighContrastChanged", "(Z)V");
        if (method != NULL) {
            (*env)->CallStaticVoidMethod(env, bridgeClass, method,
                isHigh ? JNI_TRUE : JNI_FALSE);
        }
    }

    nucleus_jni_clear_exception(env);
    if (didAttach) {
        (*g_jvm)->DetachCurrentThread(g_jvm);
    }
}

static void notifyAccentPaletteChanged(const jint *palette) {
    if (g_jvm == NULL) return;

    JNIEnv *env = NULL;
    jint attached = (*g_jvm)->GetEnv(g_jvm, (void **)&env, JNI_VERSION_1_8);
    BOOL didAttach = FALSE;
    if (attached == JNI_EDETACHED) {
        if ((*g_jvm)->AttachCurrentThreadAsDaemon(g_jvm, (void **)&env, NULL) != JNI_OK) return;
        didAttach = TRUE;
    } else if (attached != JNI_OK) {
        return;
    }

    jclass bridgeClass = (*env)->FindClass(env,
        "dev/nucleusframework/systemcolor/windows/NativeWindowsSystemColorBridge");
    if (bridgeClass != NULL) {
        jmethodID method = (*env)->GetStaticMethodID(env,
            bridgeClass, "onAccentPaletteChanged", "([I)V");
        jintArray array = method != NULL ? (*env)->NewIntArray(env, PALETTE_SIZE) : NULL;
        if (array != NULL) {
            (*env)->SetIntArrayRegion(env, array, 0, PALETTE_SIZE, palette);
            (*env)->CallStaticVoidMethod(env, bridgeClass, method, array);
            (*env)->DeleteLocalRef(env, array);
        }
        (*env)->DeleteLocalRef(env, bridgeClass);
    }

    nucleus_jni_clear_exception(env);
    if (didAttach) {
        (*g_jvm)->DetachCurrentThread(g_jvm);
    }
}

/* ------------------------------------------------------------------ */
/*  Registry watcher thread                                            */
/* ------------------------------------------------------------------ */

static DWORD WINAPI watchThreadProc(LPVOID param) {
    (void)param;

    /* One MTA membership for the thread's lifetime; readAccentPalette nests inside it. */
    HRESULT initHr = RoInitialize(RO_INIT_MULTITHREADED);

    int prevR = 0, prevG = 0, prevB = 0;
    BOOL prevHasColor = readAccentColor(&prevR, &prevG, &prevB);
    BOOL prevHighContrast = isHighContrast();
    jint prevPalette[PALETTE_SIZE];
    BOOL prevHasPalette = readAccentPalette(prevPalette);

    /* Open registry keys for notification */
    HKEY hDwmKey = NULL;
    HKEY hA11yKey = NULL;
    HKEY hAccentKey = NULL;
    RegOpenKeyExW(HKEY_CURRENT_USER, DWM_KEY, 0, KEY_NOTIFY, &hDwmKey);
    RegOpenKeyExW(HKEY_CURRENT_USER, A11Y_KEY, 0, KEY_NOTIFY, &hA11yKey);
    /* The shell writes the generated shades (AccentPalette) here, after the DWM key. */
    RegOpenKeyExW(HKEY_CURRENT_USER, ACCENT_KEY, 0, KEY_NOTIFY, &hAccentKey);

    HANDLE dwmEvent = CreateEventW(NULL, FALSE, FALSE, NULL);
    HANDLE a11yEvent = CreateEventW(NULL, FALSE, FALSE, NULL);
    HANDLE accentEvent = CreateEventW(NULL, FALSE, FALSE, NULL);

    while (!g_stopFlag) {
        HANDLE waitHandles[4];
        DWORD handleCount = 0;

        /* Always include the stop event */
        waitHandles[handleCount++] = g_stopEvent;

        /* Register for DWM key changes */
        if (hDwmKey != NULL && dwmEvent != NULL) {
            RegNotifyChangeKeyValue(hDwmKey, FALSE, REG_NOTIFY_CHANGE_LAST_SET,
                dwmEvent, TRUE);
            waitHandles[handleCount++] = dwmEvent;
        }

        /* Register for accessibility key changes */
        if (hA11yKey != NULL && a11yEvent != NULL) {
            RegNotifyChangeKeyValue(hA11yKey, FALSE, REG_NOTIFY_CHANGE_LAST_SET,
                a11yEvent, TRUE);
            waitHandles[handleCount++] = a11yEvent;
        }

        /* Register for Explorer accent palette changes */
        if (hAccentKey != NULL && accentEvent != NULL) {
            RegNotifyChangeKeyValue(hAccentKey, FALSE, REG_NOTIFY_CHANGE_LAST_SET,
                accentEvent, TRUE);
            waitHandles[handleCount++] = accentEvent;
        }

        DWORD waitResult = WaitForMultipleObjects(handleCount, waitHandles, FALSE, INFINITE);

        /* Stop event signaled */
        if (waitResult == WAIT_OBJECT_0) break;

        /* Check for accent color change */
        int newR = 0, newG = 0, newB = 0;
        BOOL hasColor = readAccentColor(&newR, &newG, &newB);
        if (hasColor && (!prevHasColor || newR != prevR || newG != prevG || newB != prevB)) {
            prevR = newR; prevG = newG; prevB = newB;
            prevHasColor = TRUE;
            notifyAccentColorChanged(newR, newG, newB);
        }

        /* Check for accent palette change */
        jint newPalette[PALETTE_SIZE];
        if (readAccentPalette(newPalette)
            && (!prevHasPalette || !samePalette(prevPalette, newPalette))) {
            for (int i = 0; i < PALETTE_SIZE; i++) prevPalette[i] = newPalette[i];
            prevHasPalette = TRUE;
            notifyAccentPaletteChanged(newPalette);
        }

        /* Check for high contrast change */
        BOOL newHighContrast = isHighContrast();
        if (newHighContrast != prevHighContrast) {
            prevHighContrast = newHighContrast;
            notifyHighContrastChanged(newHighContrast);
        }
    }

    if (dwmEvent) CloseHandle(dwmEvent);
    if (a11yEvent) CloseHandle(a11yEvent);
    if (hDwmKey) RegCloseKey(hDwmKey);
    if (hA11yKey) RegCloseKey(hA11yKey);
    if (accentEvent) CloseHandle(accentEvent);
    if (hAccentKey) RegCloseKey(hAccentKey);
    if (SUCCEEDED(initHr)) RoUninitialize();

    return 0;
}

/* ------------------------------------------------------------------ */
/*  JNI exports                                                        */
/* ------------------------------------------------------------------ */

JNIEXPORT jboolean JNICALL
Java_dev_nucleusframework_systemcolor_windows_NativeWindowsSystemColorBridge_nativeGetAccentColor(
    JNIEnv *env, jclass clazz, jintArray out) {
    (void)clazz;
    int r = 0, g = 0, b = 0;
    if (!readAccentColor(&r, &g, &b)) return JNI_FALSE;
    jint rgb[3];
    rgb[0] = r; rgb[1] = g; rgb[2] = b;
    (*env)->SetIntArrayRegion(env, out, 0, 3, rgb);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_dev_nucleusframework_systemcolor_windows_NativeWindowsSystemColorBridge_nativeGetAccentPalette(
    JNIEnv *env, jclass clazz, jintArray out) {
    (void)clazz;
    jint palette[PALETTE_SIZE];
    if (!readAccentPalette(palette)) return JNI_FALSE;
    (*env)->SetIntArrayRegion(env, out, 0, PALETTE_SIZE, palette);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_dev_nucleusframework_systemcolor_windows_NativeWindowsSystemColorBridge_nativeIsHighContrast(
    JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return isHighContrast() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_dev_nucleusframework_systemcolor_windows_NativeWindowsSystemColorBridge_nativeIsAccentColorSupported(
    JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    int r, g, b;
    return readAccentColor(&r, &g, &b) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_dev_nucleusframework_systemcolor_windows_NativeWindowsSystemColorBridge_nativeStartObserving(
    JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    if (g_watchThread != NULL) return;

    g_stopFlag = 0;
    g_stopEvent = CreateEventW(NULL, TRUE, FALSE, NULL);
    g_watchThread = CreateThread(NULL, 0, watchThreadProc, NULL, 0, NULL);
}

JNIEXPORT void JNICALL
Java_dev_nucleusframework_systemcolor_windows_NativeWindowsSystemColorBridge_nativeStopObserving(
    JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    if (g_watchThread == NULL) return;

    g_stopFlag = 1;
    if (g_stopEvent) SetEvent(g_stopEvent);
    WaitForSingleObject(g_watchThread, 5000);
    CloseHandle(g_watchThread);
    g_watchThread = NULL;
    if (g_stopEvent) { CloseHandle(g_stopEvent); g_stopEvent = NULL; }
}
