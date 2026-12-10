// Windows backend of the media-player module: one IMFMediaEngine per session, in frame-server
// mode. Frames go GPU to GPU: TransferVideoFrame writes into a shared, keyed-mutex D3D11 texture
// that window-runtime's TextureView imports into the window's ANGLE context. Nothing is copied
// on the CPU. Audio, seeking, rate and HLS are the engine's.
//
// Rules (docs/internals/media-player.md, "Windows"):
//  - Sessions are registry ids, never pointers; a call on a released id does nothing.
//  - Engine calls and texture work happen under the session lock, never inside EventNotify
//    (which only reads, reports and returns) and never while calling into the JVM.
//  - Every event is reported at most once per session and never after release() returned.
//  - Strings cross JNI as UTF-16.

#include <windows.h>
#include <d3d11.h>
#include <dxgi.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mfmediaengine.h>
#include <mfreadwrite.h>
#include <mferror.h>
#include <wrl/client.h>
#include <shellapi.h>
#include <jni.h>
#include "../jni/nucleus_media_engine_jni.h"

#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstdlib>
#include <filesystem>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "../../../../../native-common/nucleus_jni.h"
#include "audio_effect.h"
#include "mediaplayer_windows_shared.h"

using Microsoft::WRL::ComPtr;

namespace {

// ---- JNI ----------------------------------------------------------------------------------

JavaVM* g_vm = nullptr;
jclass g_bridge = nullptr;
jmethodID g_onReady = nullptr;
jmethodID g_onEvent = nullptr;
jmethodID g_onError = nullptr;
jmethodID g_onTexture = nullptr;
jmethodID g_onTracks = nullptr;
jmethodID g_onFrame = nullptr;

// Event codes shared with WindowsMediaBridge.kt.
enum : jint {
    EV_BUFFERING_ON = 1,
    EV_BUFFERING_OFF = 2,
    EV_SEEKED = 3,
    EV_ENDED = 4,
    EV_VIDEO_SIZE = 5,
    EV_LOOPED = 6,
};

// A seek the engine stopped working on this long ago is over, SEEKED or not.
constexpr ULONGLONG SEEK_SETTLE_MS = 250;
// A paused seek that landed without a frame is issued again after this long, at most this often:
// an adaptive (HLS, DASH) source sometimes never hands the paused engine the frame of a seek.
constexpr ULONGLONG SEEK_FRAME_RETRY_MS = 300;
constexpr int SEEK_FRAME_RETRIES = 3;
// The frame containing a target starts at most one frame before it (4 fps and up).
constexpr long long SEEK_FRAME_TOLERANCE_MS = 250;
constexpr long long SEEK_DETOUR_MS = 1000;

// Error kinds shared with WindowsMediaBridge.kt (SessionErrorKind order).
enum : jint { ERR_SOURCE = 0, ERR_NETWORK = 1, ERR_CODEC = 2, ERR_UNKNOWN = 3 };

// The calling thread's env, attached as a daemon when it is a Media Foundation or render thread.
JNIEnv* env() {
    JNIEnv* e = nullptr;
    if (g_vm->GetEnv(reinterpret_cast<void**>(&e), JNI_VERSION_1_8) == JNI_OK) return e;
    if (g_vm->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&e), nullptr) != JNI_OK) return nullptr;
    return e;
}

jstring utf16(JNIEnv* e, const std::wstring& s) {
    return e->NewString(reinterpret_cast<const jchar*>(s.data()), static_cast<jsize>(s.size()));
}

std::wstring fromJava(JNIEnv* e, jstring s) {
    if (!s) return {};
    const jsize n = e->GetStringLength(s);
    std::wstring out(static_cast<size_t>(n), L'\0');
    e->GetStringRegion(s, 0, n, reinterpret_cast<jchar*>(out.data()));
    return out;
}

// NUCLEUS_MEDIA_TRACE=1: every engine event and command on stderr, for diagnosing an engine
// that goes silent (the contract's timeouts only say that it did).
bool trace() {
    static const bool on = [] {
        wchar_t v[8] = {};
        return GetEnvironmentVariableW(L"NUCLEUS_MEDIA_TRACE", v, 8) > 0 && v[0] == L'1';
    }();
    return on;
}

#define TRACE(...)                                           \
    do {                                                     \
        if (trace()) {                                       \
            fprintf(stderr, "[nucleus_media] " __VA_ARGS__); \
            fputc('\n', stderr);                             \
            fflush(stderr);                                  \
        }                                                    \
    } while (0)

// ---- D3D11 device shared by every session -------------------------------------------------

using Device = NmDevice;

std::mutex g_deviceLock;
std::weak_ptr<Device> g_device;

std::shared_ptr<Device> acquireDevice(HRESULT* hrOut) {
    std::lock_guard<std::mutex> lock(g_deviceLock);
    if (auto d = g_device.lock()) {
        // A removed device (driver reset, TDR) is replaced for the sessions opened from now on.
        if (d->device->GetDeviceRemovedReason() == S_OK) return d;
    }
    auto d = std::make_shared<Device>();
    const UINT flags = D3D11_CREATE_DEVICE_VIDEO_SUPPORT | D3D11_CREATE_DEVICE_BGRA_SUPPORT;
    static const D3D_FEATURE_LEVEL levels[] = {D3D_FEATURE_LEVEL_11_1, D3D_FEATURE_LEVEL_11_0,
                                               D3D_FEATURE_LEVEL_10_1, D3D_FEATURE_LEVEL_10_0};
    HRESULT hr = D3D11CreateDevice(nullptr, D3D_DRIVER_TYPE_HARDWARE, nullptr, flags, levels, ARRAYSIZE(levels),
                                   D3D11_SDK_VERSION, &d->device, nullptr, &d->context);
    if (FAILED(hr)) {
        // No hardware device (remote session, basic display driver): WARP decodes in software.
        hr = D3D11CreateDevice(nullptr, D3D_DRIVER_TYPE_WARP, nullptr, flags, levels, ARRAYSIZE(levels),
                               D3D11_SDK_VERSION, &d->device, nullptr, &d->context);
    }
    if (FAILED(hr)) {
        *hrOut = hr;
        return nullptr;
    }
    // The engine's worker threads and our render threads share this device.
    ComPtr<ID3D10Multithread> mt;
    if (SUCCEEDED(d->device.As(&mt))) mt->SetMultithreadProtected(TRUE);
    UINT token = 0;
    hr = MFCreateDXGIDeviceManager(&token, &d->manager);
    if (SUCCEEDED(hr)) hr = d->manager->ResetDevice(d->device.Get(), token);
    if (FAILED(hr)) {
        *hrOut = hr;
        return nullptr;
    }
    g_device = d;
    return d;
}

// ---- Sessions ------------------------------------------------------------------------------

struct Session;
std::mutex g_registryLock;
std::map<jlong, std::shared_ptr<Session>> g_sessions;

std::shared_ptr<Session> find(jlong id) {
    std::lock_guard<std::mutex> lock(g_registryLock);
    auto it = g_sessions.find(id);
    return it == g_sessions.end() ? nullptr : it->second;
}

class Notify;

struct Session : std::enable_shared_from_this<Session> {
    const jlong id;
    std::shared_ptr<Device> device;

    std::mutex lock;  // engine calls, texture
    std::mutex refLock;  // the engine pointer itself, for EventNotify's reads
    ComPtr<IMFMediaEngine> engine;
    ComPtr<IMFMediaEngineEx> engineEx;
    ComPtr<ID3D11Texture2D> texture;
    ComPtr<IDXGIKeyedMutex> keyedMutex;
    UINT texWidth = 0, texHeight = 0;

    bool localFile = false;
    std::thread render;
    HANDLE timer = nullptr;
    std::atomic<bool> running{false};
    std::atomic<bool> released{false};
    std::atomic<bool> ready{false};
    std::atomic<bool> errored{false};
    std::atomic<bool> playing{false};
    std::atomic<long long> positionMs{0};
    std::atomic<long long> presentedMs{-1};  // start of the frame last transferred, rounded up
    std::atomic<long long> framesShown{0};    // frames transferred since the session opened
    ComPtr<AudioEffect> effect;               // gain, equalizer and level meter, inserted at open
    std::atomic<bool> looping{false};
    std::atomic<bool> seekPending{false};      // one of ours is in flight, until its SEEKED
    std::atomic<long long> queuedSeekMs{-1};    // the latest seek asked while one was in flight
    ULONGLONG seekIssuedAt = 0;                 // under the lock
    long long frameWantedMs = -1;               // a paused seek's target, until a frame follows it; under the lock
    ULONGLONG frameWantedSince = 0;             // when that seek landed; under the lock
    int frameRetries = 0;                       // under the lock
    UINT lastWidth = 0, lastHeight = 0;
    bool audioOnly = false;  // an MF_MEDIA_ENGINE_AUDIOONLY engine: no picture is ever decoded
    std::atomic<long long> seekableStart{-1}, seekableEnd{-1};  // a live stream's window, render thread
    DWORD defaultAudio = MAXDWORD;  // the audio stream selected when it opened
    std::mutex reportLock;          // one track report at a time: the last delivered is the last read

    explicit Session(jlong id) : id(id) {}

    void reportTracks();

    // Events: dropped once released, so nothing reaches the JVM after release() returns.
    void event(jint type, jlong value) {
        if (released) return;
        if (JNIEnv* e = env()) {
            e->CallStaticVoidMethod(g_bridge, g_onEvent, id, type, value);
            nucleus_jni_clear_exception(e);
        }
    }

    void error(jint kind, const std::wstring& message) {
        if (released || errored.exchange(true)) return;
        if (JNIEnv* e = env()) {
            jstring m = utf16(e, message);
            e->CallStaticVoidMethod(g_bridge, g_onError, id, kind, m);
            nucleus_jni_clear_exception(e);
            e->DeleteLocalRef(m);
        }
    }

    // EventNotify's own reference: release() may drop the session's while a notification runs.
    ComPtr<IMFMediaEngine> engineRef() {
        std::lock_guard<std::mutex> l(refLock);
        return engine;
    }

    void reportReady(IMFMediaEngine* engine);

    // Under the lock. Accurate seek, not to the nearest key frame: the position is the one asked for.
    void issueSeek(long long ms) {
        seekPending = true;
        seekIssuedAt = GetTickCount64();
        if (!playing && !audioOnly) {
            if (frameWantedMs != ms) frameRetries = 0;
            frameWantedMs = ms;
            frameWantedSince = 0;
        }
        const double t = ms / 1000.0;
        if (engineEx) engineEx->SetCurrentTimeEx(t, MF_MEDIA_ENGINE_SEEK_MODE_NORMAL);
        else engine->SetCurrentTime(t);
        positionMs = ms;
    }
    void renderLoop();
    bool ensureTexture(UINT w, UINT h, bool* changed);
};

// ---- Engine notifications ------------------------------------------------------------------

class Notify : public IMFMediaEngineNotify {
public:
    explicit Notify(std::weak_ptr<Session> s) : session_(std::move(s)) {}

    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override {
        if (riid == __uuidof(IUnknown) || riid == __uuidof(IMFMediaEngineNotify)) {
            *ppv = static_cast<IMFMediaEngineNotify*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return ++refs_; }
    STDMETHODIMP_(ULONG) Release() override {
        ULONG r = --refs_;
        if (r == 0) delete this;
        return r;
    }

    // Engine worker thread. Reads and reports only: no lock, no engine command.
    STDMETHODIMP EventNotify(DWORD event, DWORD_PTR param1, DWORD param2) override;

private:
    std::atomic<ULONG> refs_{1};
    std::weak_ptr<Session> session_;
};

jint classify(USHORT code, HRESULT hr) {
    switch (hr) {
    case HRESULT_FROM_WIN32(ERROR_FILE_NOT_FOUND):
    case HRESULT_FROM_WIN32(ERROR_PATH_NOT_FOUND):
    case HRESULT_FROM_WIN32(ERROR_ACCESS_DENIED):
    case HRESULT_FROM_WIN32(ERROR_INVALID_NAME):
    case MF_E_UNSUPPORTED_SCHEME:
    case MF_E_UNSUPPORTED_BYTESTREAM_TYPE:
    case MF_E_INVALID_FILE_FORMAT:
        return ERR_SOURCE;
    case MF_E_TOPO_CODEC_NOT_FOUND:
    case MF_E_UNSUPPORTED_FORMAT:
    case MF_E_INVALIDMEDIATYPE:
    case MF_E_TRANSFORM_NOT_POSSIBLE_FOR_CURRENT_MEDIATYPE_COMBINATION:
        return ERR_CODEC;
    default:
        break;
    }
    // NS_E_SERVER_NOT_FOUND: what the network source reports, after ~15 s of retries, for a host
    // that refuses or does not answer.
    if (hr == static_cast<HRESULT>(0xC00D0035)) return ERR_NETWORK;
    // HTTP_E_STATUS_* (0x8019xxxx): the server answered, the resource is the problem.
    if ((hr & 0xFFFF0000) == 0x80190000) return ERR_SOURCE;
    // WININET / WinHTTP transport errors: the connection is.
    if ((hr & 0xFFFF0000) == 0x80072000 || hr == MF_E_NET_TIMEOUT || hr == MF_E_NETWORK_RESOURCE_FAILURE)
        return ERR_NETWORK;
    switch (code) {
    case MF_MEDIA_ENGINE_ERR_NETWORK: return ERR_NETWORK;
    case MF_MEDIA_ENGINE_ERR_DECODE: return ERR_CODEC;
    case MF_MEDIA_ENGINE_ERR_SRC_NOT_SUPPORTED: return ERR_SOURCE;
    default: return ERR_UNKNOWN;
    }
}

STDMETHODIMP Notify::EventNotify(DWORD event, DWORD_PTR param1, DWORD param2) {
    auto s = session_.lock();
    TRACE("event %lu p1=%llu p2=%lu session=%lld", event, static_cast<unsigned long long>(param1), param2,
          s ? static_cast<long long>(s->id) : -1LL);
    if (!s || s->released) return S_OK;
    ComPtr<IMFMediaEngine> engine = s->engineRef();
    if (!engine) return S_OK;
    switch (event) {
    case MF_MEDIA_ENGINE_EVENT_CANPLAY:
        s->reportReady(engine.Get());
        break;
    case MF_MEDIA_ENGINE_EVENT_WAITING:
        if (s->ready) s->event(EV_BUFFERING_ON, 0);
        break;
    case MF_MEDIA_ENGINE_EVENT_PLAYING:
        if (s->ready) s->event(EV_BUFFERING_OFF, 0);
        break;
    case MF_MEDIA_ENGINE_EVENT_SEEKED: {
        // The engine's own loop wraps by seeking back to 0: a seek none of ours asked for.
        const bool ours = s->seekPending.exchange(false);
        // A newer seek waits for this one: the render thread issues it; only its SEEKED counts.
        if (ours && s->queuedSeekMs >= 0) break;
        if (s->ready) {
            const double t = engine->GetCurrentTime();
            const long long ms = std::isfinite(t) ? static_cast<long long>(t * 1000.0) : 0;
            s->positionMs = ms;
            if (!ours && s->looping) s->event(EV_LOOPED, 0);
            else s->event(EV_SEEKED, ms);
        }
        break;
    }
    case MF_MEDIA_ENGINE_EVENT_TRACKSCHANGE:
        if (s->ready) s->reportTracks();
        break;
    case MF_MEDIA_ENGINE_EVENT_ENDED:
        if (s->ready) s->event(EV_ENDED, 0);
        break;
    case MF_MEDIA_ENGINE_EVENT_FORMATCHANGE:
        if (s->ready) {
            DWORD w = 0, h = 0;
            if (SUCCEEDED(engine->GetNativeVideoSize(&w, &h)) && (w != s->lastWidth || h != s->lastHeight)) {
                s->lastWidth = w;
                s->lastHeight = h;
                s->event(EV_VIDEO_SIZE, (static_cast<jlong>(w) << 32) | h);
                s->reportTracks();
            }
        }
        break;
    case MF_MEDIA_ENGINE_EVENT_ERROR: {
        ComPtr<IMFMediaError> err;
        USHORT code = static_cast<USHORT>(param1);
        HRESULT hr = static_cast<HRESULT>(param2);
        if (SUCCEEDED(engine->GetError(&err)) && err) {
            code = err->GetErrorCode();
            hr = err->GetExtendedErrorCode();
        }
        wchar_t msg[96];
        swprintf_s(msg, L"Media Foundation error %u (hr 0x%08lX)", code, static_cast<unsigned long>(hr));
        s->error(classify(code, hr), msg);
        break;
    }
    default:
        break;
    }
    return S_OK;
}

// ---- Ready -----------------------------------------------------------------------------------

std::wstring stringAttribute(IMFMediaEngineEx* ex, REFGUID key) {
    PROPVARIANT v;
    PropVariantInit(&v);
    std::wstring out;
    if (SUCCEEDED(ex->GetPresentationAttribute(key, &v)) && v.vt == VT_LPWSTR && v.pwszVal) out = v.pwszVal;
    PropVariantClear(&v);
    return out;
}

std::wstring streamString(IMFMediaEngineEx* ex, DWORD stream, REFGUID key) {
    PROPVARIANT v;
    PropVariantInit(&v);
    std::wstring out;
    if (SUCCEEDED(ex->GetStreamAttribute(stream, key, &v)) && v.vt == VT_LPWSTR && v.pwszVal) out = v.pwszVal;
    PropVariantClear(&v);
    return out;
}

UINT64 uint64Attribute(IMFMediaEngineEx* ex, DWORD stream, REFGUID key) {
    PROPVARIANT v;
    PropVariantInit(&v);
    UINT64 out = 0;
    HRESULT hr = stream == MAXDWORD ? ex->GetPresentationAttribute(key, &v) : ex->GetStreamAttribute(stream, key, &v);
    if (SUCCEEDED(hr)) {
        if (v.vt == VT_UI8) out = v.uhVal.QuadPart;
        else if (v.vt == VT_UI4) out = v.ulVal;
    }
    PropVariantClear(&v);
    return out;
}

bool isMajor(IMFMediaEngineEx* ex, DWORD stream, REFGUID major) {
    PROPVARIANT v;
    PropVariantInit(&v);
    bool out = SUCCEEDED(ex->GetStreamAttribute(stream, MF_MT_MAJOR_TYPE, &v)) && v.vt == VT_CLSID && v.puuid &&
               *v.puuid == major;
    PropVariantClear(&v);
    return out;
}

void Session::reportReady(IMFMediaEngine* eng) {
    if (ready.exchange(true) || released) return;
    ComPtr<IMFMediaEngineEx> ex;
    eng->QueryInterface(IID_PPV_ARGS(&ex));
    const double d = eng->GetDuration();
    const long long durationMs = std::isfinite(d) && d > 0 ? static_cast<long long>(d * 1000.0) : 0;
    const BOOL hasVideo = audioOnly ? FALSE : eng->HasVideo();
    const BOOL hasAudio = eng->HasAudio();
    DWORD w = 0, h = 0;
    if (hasVideo) eng->GetNativeVideoSize(&w, &h);
    lastWidth = w;
    lastHeight = h;

    std::wstring mime;
    long long bitrate = 0;
    float fps = 0;
    int channels = 0, sampleRate = 0;
    if (ex) {
        mime = stringAttribute(ex.Get(), MF_PD_MIME_TYPE);
        bitrate = static_cast<long long>(uint64Attribute(ex.Get(), MAXDWORD, MF_PD_AUDIO_ENCODING_BITRATE) +
                                         uint64Attribute(ex.Get(), MAXDWORD, MF_PD_VIDEO_ENCODING_BITRATE));
        DWORD streams = 0;
        ex->GetNumberOfStreams(&streams);
        for (DWORD i = 0; i < streams; i++) {
            BOOL selected = FALSE;
            if (isMajor(ex.Get(), i, MFMediaType_Audio) && defaultAudio == MAXDWORD &&
                SUCCEEDED(ex->GetStreamSelection(i, &selected)) && selected) {
                defaultAudio = i;
            }
            if (isMajor(ex.Get(), i, MFMediaType_Video)) {
                const UINT64 rate = uint64Attribute(ex.Get(), i, MF_MT_FRAME_RATE);
                const UINT32 num = static_cast<UINT32>(rate >> 32), den = static_cast<UINT32>(rate);
                if (den) fps = static_cast<float>(num) / den;
            } else if (isMajor(ex.Get(), i, MFMediaType_Audio)) {
                channels = static_cast<int>(uint64Attribute(ex.Get(), i, MF_MT_AUDIO_NUM_CHANNELS));
                sampleRate = static_cast<int>(uint64Attribute(ex.Get(), i, MF_MT_AUDIO_SAMPLES_PER_SECOND));
            }
        }
    }
    if (JNIEnv* e = env()) {
        jstring m = mime.empty() ? nullptr : utf16(e, mime);
        e->CallStaticVoidMethod(g_bridge, g_onReady, id, static_cast<jlong>(durationMs), static_cast<jint>(w),
                                static_cast<jint>(h), static_cast<jboolean>(hasVideo), static_cast<jboolean>(hasAudio),
                                m, static_cast<jlong>(bitrate), static_cast<jfloat>(fps), static_cast<jint>(channels),
                                static_cast<jint>(sampleRate));
        nucleus_jni_clear_exception(e);
        if (m) e->DeleteLocalRef(m);
    }
    reportTracks();
}

// One track per line, fields split by a tab: id, label, language, width, height, bitrate, selected.
// The engine adapts video variants by itself and shows none of them: one video track, the one on
// screen, at the size reported for the picture (an adaptive source's native size is the largest
// variant's). Subtitles carried by the media are not read here (IMFTimedText proved unreliable).
void Session::reportTracks() {
    if (released || !ready) return;
    std::lock_guard<std::mutex> order(reportLock);
    std::wstring out;
    {
        std::lock_guard<std::mutex> l(refLock);
        if (!engine) return;
        if (!audioOnly && engine->HasVideo()) {
            out += L"v:0\t\t\t" + std::to_wstring(lastWidth) + L"\t" + std::to_wstring(lastHeight) + L"\t0\t1\n";
        }
        if (engineEx) {
            DWORD streams = 0;
            engineEx->GetNumberOfStreams(&streams);
            for (DWORD i = 0; i < streams; i++) {
                if (!isMajor(engineEx.Get(), i, MFMediaType_Audio)) continue;
                BOOL selected = FALSE;
                engineEx->GetStreamSelection(i, &selected);
                out += L"a:" + std::to_wstring(i) + L"\t" + streamString(engineEx.Get(), i, MF_SD_STREAM_NAME) + L"\t" +
                       streamString(engineEx.Get(), i, MF_SD_LANGUAGE) + L"\t0\t0\t0\t" + (selected ? L"1" : L"0") + L"\n";
            }
        }
    }
    if (JNIEnv* e = env()) {
        jstring j = utf16(e, out);
        e->CallStaticVoidMethod(g_bridge, g_onTracks, id, j);
        nucleus_jni_clear_exception(e);
        e->DeleteLocalRef(j);
    }
}

// ---- Frames ----------------------------------------------------------------------------------

bool Session::ensureTexture(UINT w, UINT h, bool* changed) {
    if (texture && w == texWidth && h == texHeight) return true;
    texture.Reset();
    keyedMutex.Reset();
    D3D11_TEXTURE2D_DESC desc = {};
    desc.Width = w;
    desc.Height = h;
    desc.MipLevels = 1;
    desc.ArraySize = 1;
    desc.Format = DXGI_FORMAT_R8G8B8A8_UNORM;  // what TextureView imports
    desc.SampleDesc.Count = 1;
    desc.Usage = D3D11_USAGE_DEFAULT;
    desc.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;
    desc.MiscFlags = D3D11_RESOURCE_MISC_SHARED_KEYEDMUTEX;
    if (FAILED(device->device->CreateTexture2D(&desc, nullptr, &texture))) return false;
    if (FAILED(texture.As(&keyedMutex))) {
        texture.Reset();
        return false;
    }
    texWidth = w;
    texHeight = h;
    *changed = true;
    return true;
}

void Session::renderLoop() {
    // Paced by a high-resolution waitable timer: Sleep() rounds to the 15.6 ms tick, too coarse
    // for 60 fps video.
    const LARGE_INTEGER due = {{static_cast<DWORD>(-40'000), -1}};  // 4 ms, relative
    while (running) {
        bool newTexture = false, frame = false, seekLanded = false;
        HANDLE shared = nullptr;
        UINT w = 0, h = 0;
        {
            std::lock_guard<std::mutex> l(lock);
            if (!running) break;
            if (ready && engine) {
                // A seek asked while another was in flight: the engine drops one issued mid-seek.
                // Some sources (ASF) do not always answer a seek with SEEKED: once the engine is no
                // longer seeking, the seek is over whatever it said.
                if (seekPending && !engine->IsSeeking() && GetTickCount64() - seekIssuedAt > SEEK_SETTLE_MS) {
                    seekPending = false;
                    if (queuedSeekMs < 0) seekLanded = true;
                }
                const long long queued = queuedSeekMs.load();
                if (queued >= 0 && !seekPending) {
                    queuedSeekMs = -1;
                    issueSeek(queued);
                }
                // A live stream (no finite duration): its seekable window, for the DVR.
                if (!std::isfinite(engine->GetDuration())) {
                    ComPtr<IMFMediaTimeRange> range;
                    double a = 0, b = 0;
                    if (SUCCEEDED(engine->GetSeekable(&range)) && range && range->GetLength() > 0 &&
                        SUCCEEDED(range->GetStart(0, &a)) && SUCCEEDED(range->GetEnd(range->GetLength() - 1, &b))) {
                        seekableStart = static_cast<long long>(a * 1000.0);
                        seekableEnd = static_cast<long long>(b * 1000.0);
                    }
                }
                const double t = engine->GetCurrentTime();
                if (std::isfinite(t)) {
                    const long long now = static_cast<long long>(t * 1000.0);
                    positionMs = now;
                }
                LONGLONG pts = 0;
                if (!audioOnly && engine->HasVideo() && engine->OnVideoStreamTick(&pts) == S_OK) {
                    DWORD vw = 0, vh = 0;
                    if (SUCCEEDED(engine->GetNativeVideoSize(&vw, &vh)) && vw && vh &&
                        ensureTexture(vw, vh, &newTexture)) {
                        if (keyedMutex->AcquireSync(0, 100) == S_OK) {
                            const MFVideoNormalizedRect src = {0.f, 0.f, 1.f, 1.f};
                            const RECT dst = {0, 0, static_cast<LONG>(vw), static_cast<LONG>(vh)};
                            const MFARGB black = {0, 0, 0, 255};
                            frame = SUCCEEDED(engine->TransferVideoFrame(texture.Get(), &src, &dst, &black));
                            // pts is in 100 ns units; rounded up so the frame containing it is this one.
                            if (frame && pts >= 0) presentedMs = (pts + 9'999) / 10'000;
                            if (frame) framesShown++;
                            keyedMutex->ReleaseSync(0);
                        }
                        if (newTexture) {
                            ComPtr<IDXGIResource> res;
                            if (SUCCEEDED(texture.As(&res))) res->GetSharedHandle(&shared);
                            w = vw;
                            h = vh;
                        }
                    }
                }
                // A paused seek is over when the frame at its target is transferred; if none comes
                // once it landed, it is issued again.
                if (frameWantedMs >= 0 &&
                    (playing || (frame && std::llabs(presentedMs - frameWantedMs) <= SEEK_FRAME_TOLERANCE_MS))) {
                    frameWantedMs = -1;
                } else if (frameWantedMs >= 0 && !seekPending && queuedSeekMs < 0) {
                    const ULONGLONG now = GetTickCount64();
                    if (!frameWantedSince) {
                        frameWantedSince = now;
                    } else if (now - frameWantedSince > SEEK_FRAME_RETRY_MS) {
                        if (frameRetries++ < SEEK_FRAME_RETRIES) {
                            // Seeking to the same time again does nothing: through another position
                            // first (its SEEKED is a superseded one's, not reported), then back.
                            TRACE("seek session=%lld to=%lld again: no frame", static_cast<long long>(id), frameWantedMs);
                            const long long detour = frameWantedMs >= SEEK_DETOUR_MS ? 0 : frameWantedMs + SEEK_DETOUR_MS;
                            seekPending = true;
                            seekIssuedAt = now;
                            queuedSeekMs = frameWantedMs;
                            frameWantedSince = 0;
                            if (engineEx) engineEx->SetCurrentTimeEx(detour / 1000.0, MF_MEDIA_ENGINE_SEEK_MODE_NORMAL);
                            else engine->SetCurrentTime(detour / 1000.0);
                        } else {
                            frameWantedMs = -1;
                        }
                    }
                }
            }
        }
        // Into the JVM outside the lock.
        if (newTexture && shared && !released) {
            if (JNIEnv* e = env()) {
                e->CallStaticVoidMethod(g_bridge, g_onTexture, id,
                                        static_cast<jlong>(reinterpret_cast<intptr_t>(shared)), static_cast<jint>(w),
                                        static_cast<jint>(h));
                nucleus_jni_clear_exception(e);
            }
        }
        if (seekLanded && !released) event(EV_SEEKED, positionMs);
        if (frame && !released) {
            if (JNIEnv* e = env()) {
                e->CallStaticVoidMethod(g_bridge, g_onFrame, id);
                nucleus_jni_clear_exception(e);
            }
        }
        if (timer && SetWaitableTimer(timer, &due, 0, nullptr, nullptr, FALSE)) {
            WaitForSingleObject(timer, 50);
        } else {
            Sleep(4);
        }
    }
    g_vm->DetachCurrentThread();
}

// ---- Commands --------------------------------------------------------------------------------

std::shared_ptr<Session> open(jlong id, const std::wstring& uri, bool audioOnly, std::wstring* failure, jint* kind) {
    HRESULT hr = S_OK;
    auto device = acquireDevice(&hr);
    if (!device) {
        *failure = L"No Direct3D 11 device (hr 0x" + std::to_wstring(static_cast<unsigned long>(hr)) + L")";
        *kind = ERR_UNKNOWN;
        return nullptr;
    }
    auto s = std::make_shared<Session>(id);
    s->device = device;
    s->audioOnly = audioOnly;
    s->localFile = std::filesystem::path(uri).is_absolute();

    ComPtr<IMFMediaEngineClassFactory> factory;
    ComPtr<IMFAttributes> attrs;
    Notify* notify = new Notify(s);
    hr = CoCreateInstance(CLSID_MFMediaEngineClassFactory, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&factory));
    if (SUCCEEDED(hr)) hr = MFCreateAttributes(&attrs, 3);
    if (SUCCEEDED(hr)) hr = attrs->SetUnknown(MF_MEDIA_ENGINE_DXGI_MANAGER, device->manager.Get());
    if (SUCCEEDED(hr)) hr = attrs->SetUnknown(MF_MEDIA_ENGINE_CALLBACK, notify);
    if (SUCCEEDED(hr)) hr = attrs->SetUINT32(MF_MEDIA_ENGINE_VIDEO_OUTPUT_FORMAT, DXGI_FORMAT_R8G8B8A8_UNORM);
    // An audio player: the engine renders the audio streams only, a video stream is never decoded.
    if (SUCCEEDED(hr)) hr = factory->CreateInstance(audioOnly ? MF_MEDIA_ENGINE_AUDIOONLY : 0, attrs.Get(), &s->engine);
    notify->Release();
    if (FAILED(hr)) {
        wchar_t msg[96];
        swprintf_s(msg, L"Cannot create the Media Foundation engine (hr 0x%08lX)", static_cast<unsigned long>(hr));
        *failure = msg;
        *kind = ERR_UNKNOWN;
        return nullptr;
    }
    s->engine.As(&s->engineEx);
    // Our audio effect (loudness, equalizer, level), in every engine; optional: a source whose
    // audio cannot go through it plays without it.
    if (s->engineEx) {
        s->effect.Attach(new AudioEffect());
        if (FAILED(s->engineEx->InsertAudioEffect(s->effect.Get(), TRUE))) s->effect.Reset();
    }
    s->engine->SetAutoPlay(FALSE);
    s->engine->SetLoop(FALSE);  // nSetLooping turns the native loop on
    s->engine->SetPreload(MF_MEDIA_ENGINE_PRELOAD_AUTOMATIC);

    {
        std::lock_guard<std::mutex> l(g_registryLock);
        g_sessions[id] = s;
    }
    s->timer = CreateWaitableTimerExW(nullptr, nullptr, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS);
    if (!s->timer) s->timer = CreateWaitableTimerW(nullptr, FALSE, nullptr);
    s->running = true;
    s->render = std::thread([s] { s->renderLoop(); });

    BSTR source = SysAllocString(uri.c_str());
    {
        std::lock_guard<std::mutex> l(s->lock);
        hr = s->engine->SetSource(source);
    }
    SysFreeString(source);
    TRACE("SetSource session=%lld hr=0x%08lX", static_cast<long long>(id), static_cast<unsigned long>(hr));
    if (FAILED(hr)) {
        wchar_t msg[96];
        swprintf_s(msg, L"Cannot open the source (hr 0x%08lX)", static_cast<unsigned long>(hr));
        s->error(classify(MF_MEDIA_ENGINE_ERR_SRC_NOT_SUPPORTED, hr), msg);
    }
    return s;
}

void release(jlong id) {
    std::shared_ptr<Session> s;
    {
        std::lock_guard<std::mutex> l(g_registryLock);
        auto it = g_sessions.find(id);
        if (it == g_sessions.end()) return;
        s = it->second;
        g_sessions.erase(it);
    }
    s->released = true;
    s->running = false;
    if (s->render.joinable()) s->render.join();
    {
        std::lock_guard<std::mutex> l(s->lock);
        if (s->engine) s->engine->Shutdown();
        s->engineEx.Reset();
        std::lock_guard<std::mutex> r(s->refLock);
        s->engine.Reset();
        s->keyedMutex.Reset();
        s->texture.Reset();
    }
    if (s->timer) CloseHandle(s->timer);
    s->timer = nullptr;
}

template <class F> void withEngine(jlong id, F f) {
    if (auto s = find(id)) {
        std::lock_guard<std::mutex> l(s->lock);
        if (s->engine && !s->released) f(*s);
    }
}

}  // namespace

// ---- Shared with sample_renderer_windows.cpp ------------------------------------------------------

std::shared_ptr<NmDevice> nmAcquireDevice(HRESULT* hr) { return acquireDevice(hr); }

JNIEnv* nmEnv() { return env(); }

void nmDetach() { g_vm->DetachCurrentThread(); }

bool nmTrace() { return trace(); }

bool nmSimulatedMissing(const char* codec) {
    static const std::string list = [] {
        char v[256] = {};
        const DWORD n = GetEnvironmentVariableA("NUCLEUS_MEDIA_MISSING_CODECS", v, sizeof v);
        return n > 0 && n < sizeof v ? "," + std::string(v) + "," : std::string();
    }();
    return !list.empty() && codec && list.find("," + std::string(codec) + ",") != std::string::npos;
}

bool nmHasDecoder(REFGUID major, REFGUID subtype, const char* name) {
    if (nmSimulatedMissing(name)) return false;
    MFT_REGISTER_TYPE_INFO in = {major, subtype};
    IMFActivate** activates = nullptr;
    UINT32 count = 0;
    const GUID category = major == MFMediaType_Video ? MFT_CATEGORY_VIDEO_DECODER : MFT_CATEGORY_AUDIO_DECODER;
    // Asynchronous (hardware) decoders count too: the media engine uses them.
    MFTEnumEx(category, MFT_ENUM_FLAG_ALL & ~MFT_ENUM_FLAG_FIELDOFUSE, &in, nullptr, &activates, &count);
    for (UINT32 i = 0; i < count; i++) activates[i]->Release();
    CoTaskMemFree(activates);
    return count > 0;
}

bool nmReadBack(ID3D11Device* device, ID3D11DeviceContext* context, ID3D11Texture2D* texture, IDXGIKeyedMutex* keyed,
                std::vector<int32_t>* pixels, UINT* width, UINT* height) {
    if (!device || !context || !texture) return false;
    D3D11_TEXTURE2D_DESC desc = {};
    texture->GetDesc(&desc);
    if (desc.Format != DXGI_FORMAT_R8G8B8A8_UNORM || !desc.Width || !desc.Height) return false;
    D3D11_TEXTURE2D_DESC sd = desc;
    sd.Usage = D3D11_USAGE_STAGING;
    sd.BindFlags = 0;
    sd.MiscFlags = 0;
    sd.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
    ComPtr<ID3D11Texture2D> staging;
    if (FAILED(device->CreateTexture2D(&sd, nullptr, &staging))) return false;
    if (keyed && keyed->AcquireSync(0, 200) != S_OK) return false;
    context->CopyResource(staging.Get(), texture);
    if (keyed) keyed->ReleaseSync(0);
    D3D11_MAPPED_SUBRESOURCE mapped = {};
    if (FAILED(context->Map(staging.Get(), 0, D3D11_MAP_READ, 0, &mapped))) return false;
    pixels->resize(static_cast<size_t>(desc.Width) * desc.Height);
    for (UINT y = 0; y < desc.Height; y++) {
        const BYTE* row = static_cast<const BYTE*>(mapped.pData) + static_cast<size_t>(y) * mapped.RowPitch;
        int32_t* out = pixels->data() + static_cast<size_t>(y) * desc.Width;
        for (UINT x = 0; x < desc.Width; x++) {
            const BYTE* p = row + x * 4;
            // RGBA in memory to 0xAARRGGBB; the video is opaque.
            out[x] = static_cast<int32_t>(0xFF000000u | (static_cast<uint32_t>(p[0]) << 16) |
                                          (static_cast<uint32_t>(p[1]) << 8) | p[2]);
        }
    }
    context->Unmap(staging.Get(), 0);
    *width = desc.Width;
    *height = desc.Height;
    return true;
}

namespace {

// The codecs a decoder may be missing for, by the names the JVM side gives them (CodecError.codec).
struct KnownCodec {
    const char* name;
    GUID major;
    GUID subtype;
};

const KnownCodec* knownCodecs(size_t* count) {
    static const KnownCodec table[] = {
        {"H.264", MFMediaType_Video, MFVideoFormat_H264},
        {"HEVC", MFMediaType_Video, MFVideoFormat_HEVC},
        {"HEVC", MFMediaType_Video, MFVideoFormat_HEVC_ES},
        {"VP8", MFMediaType_Video, MFVideoFormat_VP80},
        {"VP9", MFMediaType_Video, MFVideoFormat_VP90},
        {"AV1", MFMediaType_Video, MFVideoFormat_AV1},
        {"MPEG-2", MFMediaType_Video, MFVideoFormat_MPEG2},
        {"MPEG-4 Part 2", MFMediaType_Video, MFVideoFormat_MP4V},
        {"MPEG-4 Part 2", MFMediaType_Video, MFVideoFormat_M4S2},
        {"MPEG-4 Part 2", MFMediaType_Video, MFVideoFormat_MP4S},
        {"VC-1", MFMediaType_Video, MFVideoFormat_WVC1},
        {"VC-1", MFMediaType_Video, MFVideoFormat_WMV3},
        {"WMV", MFMediaType_Video, MFVideoFormat_WMV2},
        {"WMV", MFMediaType_Video, MFVideoFormat_WMV1},
        {"Motion JPEG", MFMediaType_Video, MFVideoFormat_MJPG},
        {"AAC", MFMediaType_Audio, MFAudioFormat_AAC},
        {"MP3", MFMediaType_Audio, MFAudioFormat_MP3},
        {"Opus", MFMediaType_Audio, MFAudioFormat_Opus},
        {"FLAC", MFMediaType_Audio, MFAudioFormat_FLAC},
        {"Vorbis", MFMediaType_Audio, MFAudioFormat_Vorbis},
        {"AC-3", MFMediaType_Audio, MFAudioFormat_Dolby_AC3},
        {"E-AC-3", MFMediaType_Audio, MFAudioFormat_Dolby_DDPlus},
        {"ALAC", MFMediaType_Audio, MFAudioFormat_ALAC},
        {"AMR", MFMediaType_Audio, MFAudioFormat_AMR_NB},
    };
    *count = sizeof table / sizeof table[0];
    return table;
}

// Formats that need no decoder.
bool uncompressed(REFGUID subtype) {
    return subtype == MFAudioFormat_PCM || subtype == MFAudioFormat_Float || subtype == MFVideoFormat_NV12 ||
           subtype == MFVideoFormat_RGB32 || subtype == MFVideoFormat_ARGB32 || subtype == MFVideoFormat_YUY2 ||
           subtype == MFVideoFormat_I420 || subtype == MFVideoFormat_IYUV || subtype == MFVideoFormat_P010;
}

std::string codecName(REFGUID subtype) {
    size_t n = 0;
    const KnownCodec* table = knownCodecs(&n);
    for (size_t i = 0; i < n; i++) {
        if (table[i].subtype == subtype) return table[i].name;
    }
    // A FourCC-based subtype: its FourCC.
    const DWORD fourcc = subtype.Data1;
    char name[5] = {static_cast<char>(fourcc & 0xFF), static_cast<char>((fourcc >> 8) & 0xFF),
                    static_cast<char>((fourcc >> 16) & 0xFF), static_cast<char>((fourcc >> 24) & 0xFF), 0};
    for (int i = 0; i < 4; i++) {
        if (name[i] < 0x20 || name[i] > 0x7E) return "unknown";
    }
    return name;
}

}  // namespace

// ---- JNI entry points --------------------------------------------------------------------------

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    g_vm = vm;
    JNIEnv* e = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&e), JNI_VERSION_1_8) != JNI_OK) return JNI_ERR;
    jclass cls = e->FindClass("dev/nucleusframework/mediaplayer/windows/WindowsMediaBridge");
    if (!cls) return JNI_ERR;
    g_bridge = static_cast<jclass>(e->NewGlobalRef(cls));
    g_onReady = e->GetStaticMethodID(g_bridge, "onReady", "(JJIIZZLjava/lang/String;JFII)V");
    g_onEvent = e->GetStaticMethodID(g_bridge, "onEvent", "(JIJ)V");
    g_onError = e->GetStaticMethodID(g_bridge, "onError", "(JILjava/lang/String;)V");
    g_onTexture = e->GetStaticMethodID(g_bridge, "onTexture", "(JJII)V");
    g_onTracks = e->GetStaticMethodID(g_bridge, "onTracks", "(JLjava/lang/String;)V");
    g_onFrame = e->GetStaticMethodID(g_bridge, "onFrame", "(J)V");
    if (!g_onReady || !g_onEvent || !g_onError || !g_onTexture || !g_onFrame) return JNI_ERR;
    // The demuxed sessions' renderer; an older JVM side without it still gets the engine sessions.
    if (!nmSampleRendererOnLoad(e)) nucleus_jni_clear_exception(e);
    // Every thread that calls in without COM gets the implicit MTA: the JVM's threads, the
    // engine's callbacks and our render threads all share it.
    CO_MTA_USAGE_COOKIE cookie = nullptr;
    CoIncrementMTAUsage(&cookie);
    if (FAILED(MFStartup(MF_VERSION, MFSTARTUP_FULL))) return JNI_ERR;
    return JNI_VERSION_1_8;
}

JNIEXPORT jboolean JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nOpen(
    JNIEnv* e, jclass, jlong id, jstring uri, jboolean audioOnly) {
    std::wstring failure;
    jint kind = ERR_UNKNOWN;
    auto s = open(id, fromJava(e, uri), audioOnly == JNI_TRUE, &failure, &kind);
    if (s) return JNI_TRUE;
    jstring m = utf16(e, failure);
    e->CallStaticVoidMethod(g_bridge, g_onError, id, kind, m);
    nucleus_jni_clear_exception(e);
    e->DeleteLocalRef(m);
    return JNI_FALSE;
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nPlay(JNIEnv*, jclass, jlong id) {
    withEngine(id, [](Session& s) {
        TRACE("play session=%lld paused=%d ended=%d rate=%.2f", static_cast<long long>(s.id), s.engine->IsPaused(),
              s.engine->IsEnded(), s.engine->GetPlaybackRate());
        s.engine->Play();
        s.playing = true;
    });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nPause(JNIEnv*, jclass, jlong id) {
    withEngine(id, [](Session& s) {
        TRACE("pause session=%lld", static_cast<long long>(s.id));
        s.engine->Pause();
        s.playing = false;
    });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nSeek(JNIEnv*, jclass, jlong id,
                                                                                         jlong positionMs) {
    withEngine(id, [positionMs](Session& s) {
        TRACE("seek session=%lld to=%lld pending=%d", static_cast<long long>(s.id), static_cast<long long>(positionMs),
              s.seekPending.load());
        if (s.seekPending) {
            s.queuedSeekMs = positionMs;  // the render thread issues it once the current one lands
            s.positionMs = positionMs;
        } else {
            s.issueSeek(positionMs);
        }
    });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nSetVolume(JNIEnv*, jclass,
                                                                                              jlong id, jfloat v) {
    withEngine(id, [v](Session& s) { s.engine->SetVolume(v); });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nSetRate(JNIEnv*, jclass,
                                                                                            jlong id, jfloat r) {
    withEngine(id, [r](Session& s) {
        TRACE("rate session=%lld rate=%.2f", static_cast<long long>(s.id), r);
        s.engine->SetDefaultPlaybackRate(r);
        s.engine->SetPlaybackRate(r);
    });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nSetLooping(JNIEnv*, jclass,
                                                                                               jlong id, jboolean on) {
    withEngine(id, [on](Session& s) {
        s.looping = on == JNI_TRUE;
        s.engine->SetLoop(on == JNI_TRUE);  // the engine wraps gaplessly
    });
}

JNIEXPORT jlong JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nPosition(JNIEnv*, jclass,
                                                                                              jlong id) {
    // The render thread's cached value: a getter never waits on the engine.
    auto s = find(id);
    return s ? static_cast<jlong>(s->positionMs.load()) : 0;
}

// A live stream's seekable window: start and end in ms, -1 when there is none.
JNIEXPORT jlong JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nSeekableStart(JNIEnv*, jclass,
                                                                                                   jlong id) {
    auto s = find(id);
    return s ? static_cast<jlong>(s->seekableStart.load()) : -1;
}

JNIEXPORT jlong JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nSeekableEnd(JNIEnv*, jclass,
                                                                                                 jlong id) {
    auto s = find(id);
    return s ? static_cast<jlong>(s->seekableEnd.load()) : -1;
}

JNIEXPORT jdoubleArray JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nBufferedRanges(
    JNIEnv* e, jclass, jlong id) {
    auto s = find(id);
    if (!s) return nullptr;
    std::vector<jdouble> pairs;
    {
        std::lock_guard<std::mutex> lock(s->lock);
        if (!s->engine || !s->ready) return nullptr;
        const double duration = s->engine->GetDuration();
        if (s->localFile && std::isfinite(duration) && duration > 0) {
            pairs = {0.0, duration};
        } else {
            ComPtr<IMFMediaTimeRange> ranges;
            if (FAILED(s->engine->GetBuffered(&ranges)) || !ranges) return nullptr;
            const DWORD count = ranges->GetLength();
            if (count > INT32_MAX / 2) return nullptr;
            for (DWORD i = 0; i < count; ++i) {
                double start, end;
                if (SUCCEEDED(ranges->GetStart(i, &start)) && SUCCEEDED(ranges->GetEnd(i, &end))) {
                    pairs.push_back(start);
                    pairs.push_back(end);
                }
            }
        }
    }
    const auto size = static_cast<jsize>(pairs.size());
    jdoubleArray out = e->NewDoubleArray(size);
    if (out && size) e->SetDoubleArrayRegion(out, 0, size, pairs.data());
    return out;
}

JNIEXPORT jlongArray JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nStats(JNIEnv* e, jclass,
                                                                                                jlong id) {
    auto s = find(id);
    if (!s) return nullptr;
    jlong out[4] = {s->framesShown.load(), 0, 0, 0};
    {
        std::lock_guard<std::mutex> l(s->lock);
        if (s->engine && s->ready) {
            if (s->engineEx) {
                PROPVARIANT v;
                PropVariantInit(&v);
                if (SUCCEEDED(s->engineEx->GetStatistics(MF_MEDIA_ENGINE_STATISTIC_FRAMES_DROPPED, &v))) {
                    if (v.vt == VT_UI4) out[1] = v.ulVal;
                    else if (v.vt == VT_UI8) out[1] = static_cast<jlong>(v.uhVal.QuadPart);
                }
                PropVariantClear(&v);
                // Bytes the network source read; a local file reads none.
                if (!s->localFile && SUCCEEDED(s->engineEx->GetStatistics(MF_MEDIA_ENGINE_STATISTIC_BYTES_DOWNLOADED, &v))) {
                    if (v.vt == VT_UI4) out[3] = v.ulVal;
                    else if (v.vt == VT_UI8) out[3] = static_cast<jlong>(v.uhVal.QuadPart);
                    else if (v.vt == VT_I8) out[3] = static_cast<jlong>(v.hVal.QuadPart);
                }
                PropVariantClear(&v);
            }
            // The buffered range holding the position: how far it reaches past it.
            const double now = s->engine->GetCurrentTime();
            ComPtr<IMFMediaTimeRange> ranges;
            if (std::isfinite(now) && SUCCEEDED(s->engine->GetBuffered(&ranges)) && ranges) {
                for (DWORD i = 0; i < ranges->GetLength(); i++) {
                    double a = 0, b = 0;
                    if (SUCCEEDED(ranges->GetStart(i, &a)) && SUCCEEDED(ranges->GetEnd(i, &b)) && a <= now + 0.001 &&
                        now <= b) {
                        out[2] = static_cast<jlong>((b - now) * 1000.0);
                    }
                }
            }
        }
    }
    jlongArray arr = e->NewLongArray(4);
    if (arr) e->SetLongArrayRegion(arr, 0, 4, out);
    return arr;
}

// The frame containing [positionMs] of [uri], decoded by a Source Reader of its own (no engine,
// no texture): [width, height, ARGB pixels...], or null when it cannot be read.
// Loudness ([gainDb]) and equalizer bands ([hz] / [db] pairs) of the session's audio effect.
JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nSetAudioEffects(
    JNIEnv* e, jclass, jlong id, jfloat gainDb, jfloatArray hz, jfloatArray db) {
    auto s = find(id);
    if (!s || !s->effect) return;
    const jsize n = (std::min)(e->GetArrayLength(hz), e->GetArrayLength(db));
    std::vector<jfloat> f(n), g(n);
    if (n > 0) {
        e->GetFloatArrayRegion(hz, 0, n, f.data());
        e->GetFloatArrayRegion(db, 0, n, g.data());
    }
    std::vector<std::pair<float, float>> bands;
    for (jsize i = 0; i < n; i++) bands.emplace_back(f[i], g[i]);
    s->effect->setEffects(gainDb, std::move(bands));
}

// The RMS level of the session's audio after its effect, in dBFS; NaN when not measured.
JNIEXPORT jfloat JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nOutputLevel(JNIEnv*, jclass,
                                                                                                  jlong id) {
    auto s = find(id);
    return (s && s->effect) ? s->effect->levelDb() : NAN;
}

JNIEXPORT jintArray JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nThumbnail(JNIEnv* e, jclass,
                                                                                                  jstring juri,
                                                                                                  jlong positionMs) {
    const std::wstring uri = fromJava(e, juri);
    ComPtr<IMFAttributes> attrs;
    if (FAILED(MFCreateAttributes(&attrs, 1))) return nullptr;
    attrs->SetUINT32(MF_SOURCE_READER_ENABLE_VIDEO_PROCESSING, TRUE);  // any decoder output to RGB32
    ComPtr<IMFSourceReader> reader;
    if (FAILED(MFCreateSourceReaderFromURL(uri.c_str(), attrs.Get(), &reader))) return nullptr;
    const DWORD video = static_cast<DWORD>(MF_SOURCE_READER_FIRST_VIDEO_STREAM);
    reader->SetStreamSelection(static_cast<DWORD>(MF_SOURCE_READER_ALL_STREAMS), FALSE);
    if (FAILED(reader->SetStreamSelection(video, TRUE))) return nullptr;
    ComPtr<IMFMediaType> wanted;
    if (FAILED(MFCreateMediaType(&wanted))) return nullptr;
    wanted->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
    wanted->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_RGB32);
    if (FAILED(reader->SetCurrentMediaType(video, nullptr, wanted.Get()))) return nullptr;
    ComPtr<IMFMediaType> actual;
    if (FAILED(reader->GetCurrentMediaType(video, &actual))) return nullptr;
    UINT32 w = 0, h = 0;
    if (FAILED(MFGetAttributeSize(actual.Get(), MF_MT_FRAME_SIZE, &w, &h)) || !w || !h) return nullptr;
    LONG stride = 0;
    UINT32 storedStride = 0;
    if (SUCCEEDED(actual->GetUINT32(MF_MT_DEFAULT_STRIDE, &storedStride))) {
        stride = static_cast<LONG>(static_cast<INT32>(storedStride));
    } else if (FAILED(MFGetStrideForBitmapInfoHeader(MFVideoFormat_RGB32.Data1, w, &stride))) {
        stride = static_cast<LONG>(w * 4);
    }
    // 100 ns units. The frame containing the target is the last one starting at or before it.
    const LONGLONG target = static_cast<LONGLONG>(positionMs) * 10'000;
    PROPVARIANT at;
    PropVariantInit(&at);
    at.vt = VT_I8;
    at.hVal.QuadPart = target;
    reader->SetCurrentPosition(GUID_NULL, at);
    ComPtr<IMFSample> best;
    for (int i = 0; i < 1000; i++) {
        DWORD flags = 0;
        LONGLONG ts = 0;
        ComPtr<IMFSample> sample;
        if (FAILED(reader->ReadSample(video, 0, nullptr, &flags, &ts, &sample))) break;
        if (sample) {
            if (ts > target) {
                if (!best) best = sample;
                break;
            }
            best = sample;
        }
        if (flags & MF_SOURCE_READERF_ENDOFSTREAM) break;
    }
    if (!best) return nullptr;
    ComPtr<IMFMediaBuffer> buffer;
    if (FAILED(best->ConvertToContiguousBuffer(&buffer))) return nullptr;
    BYTE* data = nullptr;
    DWORD length = 0;
    if (FAILED(buffer->Lock(&data, nullptr, &length))) return nullptr;
    const LONG rowBytes = static_cast<LONG>(w) * 4;
    const LONG absStride = stride < 0 ? -stride : stride;
    jintArray out = nullptr;
    if (static_cast<LONGLONG>(absStride) * h <= length && absStride >= rowBytes) {
        std::vector<jint> pixels(2 + static_cast<size_t>(w) * h);
        pixels[0] = static_cast<jint>(w);
        pixels[1] = static_cast<jint>(h);
        for (UINT32 y = 0; y < h; y++) {
            // A negative stride is a bottom-up image: its first row in memory is the last one.
            const BYTE* row = data + static_cast<size_t>(stride < 0 ? (h - 1 - y) : y) * absStride;
            const DWORD* px = reinterpret_cast<const DWORD*>(row);
            for (UINT32 x = 0; x < w; x++) pixels[2 + static_cast<size_t>(y) * w + x] = static_cast<jint>(0xFF000000u | (px[x] & 0xFFFFFFu));
        }
        out = e->NewIntArray(static_cast<jsize>(pixels.size()));
        if (out) e->SetIntArrayRegion(out, 0, static_cast<jsize>(pixels.size()), pixels.data());
    }
    buffer->Unlock();
    return out;
}

JNIEXPORT jlong JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nDisplayedFrame(JNIEnv*, jclass,
                                                                                                    jlong id) {
    auto s = find(id);
    return s ? static_cast<jlong>(s->presentedMs.load()) : -1;
}

// "a:<stream>": that audio stream. Video variants are the engine's; no text tracks are offered.
JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nSelectTrack(JNIEnv* e, jclass,
                                                                                                jlong id, jstring track) {
    const char* chars = e->GetStringUTFChars(track, nullptr);
    std::string t = chars ? chars : "";
    if (chars) e->ReleaseStringUTFChars(track, chars);
    if (t.size() < 3 || t[0] != 'a' || t[1] != ':') return;
    const DWORD n = static_cast<DWORD>(std::strtoul(t.c_str() + 2, nullptr, 10));
    withEngine(id, [n](Session& s) {
        if (!s.engineEx) return;
        DWORD streams = 0;
        s.engineEx->GetNumberOfStreams(&streams);
        for (DWORD i = 0; i < streams; i++) {
            if (isMajor(s.engineEx.Get(), i, MFMediaType_Audio)) s.engineEx->SetStreamSelection(i, i == n);
        }
        s.engineEx->ApplyStreamSelections();
    });
    if (auto s = find(id)) s->reportTracks();
}

// 0 audio: back to the stream it opened with. Video is adaptive already; there is no text.
JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nClearTrackSelection(
    JNIEnv*, jclass, jlong id, jint type) {
    if (type != 0) return;
    withEngine(id, [](Session& s) {
        if (!s.engineEx || s.defaultAudio == MAXDWORD) return;
        DWORD streams = 0;
        s.engineEx->GetNumberOfStreams(&streams);
        for (DWORD i = 0; i < streams; i++) {
            if (isMajor(s.engineEx.Get(), i, MFMediaType_Audio)) s.engineEx->SetStreamSelection(i, i == s.defaultAudio);
        }
        s.engineEx->ApplyStreamSelections();
    });
    if (auto s = find(id)) s->reportTracks();
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nRelease(JNIEnv*, jclass,
                                                                                            jlong id) {
    release(id);
}

// The codecs of [uri]'s streams the machine has no decoder for (Media Foundation's own source
// reads the container; nothing is decoded), or null when the source cannot be read.
JNIEXPORT jobjectArray JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nMissingCodecs(
    JNIEnv* e, jclass, jstring juri) {
    const std::wstring uri = fromJava(e, juri);
    ComPtr<IMFSourceReader> reader;
    if (FAILED(MFCreateSourceReaderFromURL(uri.c_str(), nullptr, &reader))) return nullptr;
    std::vector<std::string> missing;
    for (DWORD i = 0; i < 64; i++) {
        ComPtr<IMFMediaType> type;
        const HRESULT hr = reader->GetNativeMediaType(i, 0, &type);
        if (hr == MF_E_INVALIDSTREAMNUMBER) break;
        if (FAILED(hr)) continue;
        GUID major = GUID_NULL, sub = GUID_NULL;
        type->GetGUID(MF_MT_MAJOR_TYPE, &major);
        type->GetGUID(MF_MT_SUBTYPE, &sub);
        if ((major != MFMediaType_Video && major != MFMediaType_Audio) || uncompressed(sub)) continue;
        const std::string name = codecName(sub);
        if (nmHasDecoder(major, sub, name.c_str())) continue;
        if (std::find(missing.begin(), missing.end(), name) == missing.end()) missing.push_back(name);
    }
    jclass stringClass = e->FindClass("java/lang/String");
    jobjectArray out = e->NewObjectArray(static_cast<jsize>(missing.size()), stringClass, nullptr);
    for (size_t i = 0; out && i < missing.size(); i++) {
        jstring s = e->NewStringUTF(missing[i].c_str());
        e->SetObjectArrayElement(out, static_cast<jsize>(i), s);
        e->DeleteLocalRef(s);
    }
    return out;
}

// Whether the machine decodes [codec] (a name of knownCodecs()).
JNIEXPORT jboolean JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nHasCodec(JNIEnv* e, jclass,
                                                                                                jstring jname) {
    const char* chars = e->GetStringUTFChars(jname, nullptr);
    const std::string name = chars ? chars : "";
    if (chars) e->ReleaseStringUTFChars(jname, chars);
    size_t n = 0;
    const KnownCodec* table = knownCodecs(&n);
    bool known = false;
    for (size_t i = 0; i < n; i++) {
        if (name != table[i].name) continue;
        known = true;
        if (nmHasDecoder(table[i].major, table[i].subtype, table[i].name)) return JNI_TRUE;
    }
    // A codec this table does not know is not one a remedy can be offered for.
    return known ? JNI_FALSE : JNI_TRUE;
}

// Opens [uri] with its registered handler (a ms-windows-store: page); whether it started.
JNIEXPORT jboolean JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nOpenUri(JNIEnv* e, jclass,
                                                                                               jstring juri) {
    const std::wstring uri = fromJava(e, juri);
    const auto r = reinterpret_cast<INT_PTR>(ShellExecuteW(nullptr, L"open", uri.c_str(), nullptr, nullptr, SW_SHOWNORMAL));
    return r > 32 ? JNI_TRUE : JNI_FALSE;
}

// The frame last transferred into the session's texture: [width, height, ARGB pixels...], or null.
JNIEXPORT jintArray JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nCaptureFrame(JNIEnv* e, jclass,
                                                                                                     jlong id) {
    auto s = find(id);
    if (!s || !s->device) return nullptr;
    std::vector<int32_t> pixels;
    UINT w = 0, h = 0;
    {
        std::lock_guard<std::mutex> l(s->lock);
        if (!s->texture || s->framesShown.load() == 0) return nullptr;
        if (!nmReadBack(s->device->device.Get(), s->device->context.Get(), s->texture.Get(), s->keyedMutex.Get(), &pixels,
                        &w, &h)) {
            return nullptr;
        }
    }
    const jsize n = static_cast<jsize>(pixels.size() + 2);
    jintArray out = e->NewIntArray(n);
    if (!out) return nullptr;
    const jint size[2] = {static_cast<jint>(w), static_cast<jint>(h)};
    e->SetIntArrayRegion(out, 0, 2, size);
    e->SetIntArrayRegion(out, 2, static_cast<jsize>(pixels.size()), reinterpret_cast<const jint*>(pixels.data()));
    return out;
}

JNIEXPORT jint JNICALL Java_dev_nucleusframework_mediaplayer_windows_WindowsMediaBridge_nLiveSessions(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> l(g_registryLock);
    return static_cast<jint>(g_sessions.size()) + nmSampleRendererLive();
}

}  // extern "C"
