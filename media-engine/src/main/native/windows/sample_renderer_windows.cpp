// Windows sample renderer of the demuxed sessions (Matroska / WebM, Ogg, FLV, demuxed in Kotlin by
// DemuxedPlaybackSession): the platform half of SampleRenderer.
//  - Video: a synchronous Media Foundation decoder MFT per track (H.264, HEVC, VP8 / VP9, AV1),
//    decoding through DXVA on the process's shared D3D11 device when it can, in system memory
//    otherwise, on a worker thread of the renderer. Each output is converted at once by an
//    ID3D11VideoProcessor into an RGBA texture of our own (the decoder's surfaces go back to its
//    pool), handed to the JVM as a Frame; presenting one copies it into the session's shared
//    keyed-mutex texture, the handoff of the Media Foundation sessions.
//  - Sound: a decoder MFT (AAC, MP3, FLAC, Opus, Vorbis when the Web Media Extensions are
//    installed) or plain PCM, to float32; the effects (audio_effect.h) run on it as it is queued,
//    by presentation time. A WASAPI shared-mode stream plays it, following the clock.
//  - The clock is QueryPerformanceCounter-based; the sound follows it (a small rate correction,
//    a jump past 40 ms), so a renderer without an audio device still keeps time. Rate != 1 keeps
//    the pitch by WSOLA, or speeds the sound up like a tape (setPreservesPitch(false)).
//
// Rules (docs/internals/media-player.md, "Demuxed containers"):
//  - Renderers are registry ids; every call but the frame callbacks comes from the session's
//    control loop, one at a time, and release() comes last.
//  - Decoded frames reach the JVM (onFrameDecoded) from the renderer's decoding thread; the JVM
//    hands each back once, to present or to release.
//  - flushVideo() and release() wait for the decoding thread: no frame arrives after they return.
//  - Nothing calls into the JVM under a lock.

#include <windows.h>
#include <d3d11.h>
#include <dxgi.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mftransform.h>
#include <mferror.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <ksmedia.h>
#include <wrl/client.h>
#include <jni.h>
#include "../jni/nucleus_media_engine_jni.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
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

// Kotlin's VideoCodec and AudioCodec ordinals (engine/demuxed/SampleRenderer.kt).
enum { V_H264, V_HEVC, V_VP8, V_VP9, V_AV1, V_MPEG4, V_MPEG2, V_VC1, V_WMV3 };
enum { A_AAC, A_MP3, A_OPUS, A_FLAC, A_VORBIS, A_AC3, A_EAC3, A_PCM_S16LE, A_PCM_S16BE, A_PCM_S24LE, A_PCM_F32LE };

// The names CodecError.codec gives the audio codecs (NUCLEUS_MEDIA_MISSING_CODECS uses them too).
const char* audioName(int codec) {
    switch (codec) {
    case A_AAC: return "AAC";
    case A_MP3: return "MP3";
    case A_OPUS: return "Opus";
    case A_FLAC: return "FLAC";
    case A_VORBIS: return "Vorbis";
    case A_AC3: return "AC-3";
    case A_EAC3: return "E-AC-3";
    default: return "PCM";
    }
}

#define RTRACE(...)                                                \
    do {                                                           \
        if (nmTrace()) {                                           \
            fprintf(stderr, "[nucleus_media demux] " __VA_ARGS__); \
            fputc('\n', stderr);                                   \
            fflush(stderr);                                        \
        }                                                          \
    } while (0)

jclass g_bridge = nullptr;
jmethodID g_onFrameDecoded = nullptr, g_onDecodeFailed = nullptr, g_onTexture = nullptr, g_onFrame = nullptr;
std::atomic<int> g_live{0};

LONGLONG qpcFrequency() {
    static const LONGLONG f = [] {
        LARGE_INTEGER v;
        QueryPerformanceFrequency(&v);
        return v.QuadPart;
    }();
    return f;
}

LONGLONG qpcNow() {
    LARGE_INTEGER v;
    QueryPerformanceCounter(&v);
    return v.QuadPart;
}

std::string hrText(HRESULT hr) {
    char b[32];
    snprintf(b, sizeof b, "hr 0x%08lX", static_cast<unsigned long>(hr));
    return b;
}

// ---- Frames ------------------------------------------------------------------------------------

// RGBA textures of one size, reused: a frame's texture goes back here once shown or dropped.
struct FramePool {
    std::mutex lock;
    std::vector<ComPtr<ID3D11Texture2D>> free;
    UINT width = 0, height = 0;

    ComPtr<ID3D11Texture2D> take(ID3D11Device* device, UINT w, UINT h) {
        {
            std::lock_guard<std::mutex> l(lock);
            if (w != width || h != height) {
                free.clear();
                width = w;
                height = h;
            }
            if (!free.empty()) {
                ComPtr<ID3D11Texture2D> t = std::move(free.back());
                free.pop_back();
                return t;
            }
        }
        D3D11_TEXTURE2D_DESC desc = {};
        desc.Width = w;
        desc.Height = h;
        desc.MipLevels = 1;
        desc.ArraySize = 1;
        desc.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
        desc.SampleDesc.Count = 1;
        desc.Usage = D3D11_USAGE_DEFAULT;
        desc.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;
        ComPtr<ID3D11Texture2D> t;
        if (FAILED(device->CreateTexture2D(&desc, nullptr, &t))) return nullptr;
        return t;
    }

    void give(ComPtr<ID3D11Texture2D> t, UINT w, UINT h) {
        std::lock_guard<std::mutex> l(lock);
        if (w == width && h == height && free.size() < 8) free.push_back(std::move(t));
    }
};

// What the JVM holds between onFrameDecoded and nPresent / nReleaseFrame.
struct Frame {
    ComPtr<ID3D11Texture2D> texture;
    UINT width = 0, height = 0;
    std::shared_ptr<FramePool> pool;

    ~Frame() {
        if (pool && texture) pool->give(std::move(texture), width, height);
    }
};

// ---- Sound, timed ------------------------------------------------------------------------------

// Decoded sound by presentation time, in frames of the output rate.
struct PcmQueue {
    struct Chunk {
        LONGLONG start;
        std::vector<float> data;  // interleaved
    };
    std::deque<Chunk> chunks;
    int channels = 0;

    void clear() { chunks.clear(); }

    void add(LONGLONG start, std::vector<float>&& data) {
        Chunk c{start, std::move(data)};
        auto at = std::find_if(chunks.begin(), chunks.end(), [&](const Chunk& k) { return k.start > start; });
        chunks.insert(at, std::move(c));
    }

    LONGLONG frames(const Chunk& c) const { return channels ? static_cast<LONGLONG>(c.data.size()) / channels : 0; }

    // [count] frames from [start] into [out]; silence where nothing was queued.
    void read(LONGLONG start, int count, float* out) const {
        std::fill(out, out + static_cast<size_t>(count) * channels, 0.0f);
        const LONGLONG end = start + count;
        for (const Chunk& c : chunks) {
            const LONGLONG cs = c.start, ce = c.start + frames(c);
            if (ce <= start) continue;
            if (cs >= end) break;
            const LONGLONG from = (std::max)(cs, start), to = (std::min)(ce, end);
            std::memcpy(out + (from - start) * channels, c.data.data() + (from - cs) * channels,
                        static_cast<size_t>(to - from) * channels * sizeof(float));
        }
    }

    float at(LONGLONG frame, int channel) const {
        for (const Chunk& c : chunks) {
            if (frame < c.start) return 0.0f;
            if (frame < c.start + frames(c)) return c.data[static_cast<size_t>((frame - c.start) * channels + channel)];
        }
        return 0.0f;
    }

    // Forgets what ends before [frame].
    void dropBefore(LONGLONG frame) {
        while (!chunks.empty() && chunks.front().start + frames(chunks.front()) < frame) chunks.pop_front();
    }
};

// Time stretching that keeps the pitch (WSOLA): 20 ms Hann frames, 50% overlap, each taken where
// it continues the previous one best within ±7 ms of where the rate puts it.
struct Wsola {
    int channels = 0, hop = 0, search = 0;
    double analysis = 0;  // source frame the next frame is taken around
    LONGLONG previous = 0;
    bool primed = false;
    std::vector<float> overlap, frame, region, fifo;
    size_t fifoHead = 0;

    void setUp(int ch, int rate) {
        channels = ch;
        hop = (std::max)(16, rate / 100);
        search = (std::max)(8, rate * 7 / 1000);
        overlap.assign(static_cast<size_t>(hop) * ch, 0.0f);
        frame.assign(static_cast<size_t>(hop) * 2 * ch, 0.0f);
        reset(0);
    }

    void reset(double at) {
        analysis = at;
        primed = false;
        fifo.clear();
        fifoHead = 0;
    }

    size_t buffered() const { return channels ? (fifo.size() - fifoHead) / channels : 0; }

    // The source frame the next output frame plays.
    double cursor(double rate) const { return analysis - buffered() * rate; }

    void produce(const PcmQueue& q, float* out, int n, double rate) {
        while (buffered() < static_cast<size_t>(n)) step(q, rate);
        const size_t values = static_cast<size_t>(n) * channels;
        std::memcpy(out, fifo.data() + fifoHead, values * sizeof(float));
        fifoHead += values;
        if (fifoHead > fifo.size() / 2) {
            fifo.erase(fifo.begin(), fifo.begin() + static_cast<std::ptrdiff_t>(fifoHead));
            fifoHead = 0;
        }
    }

    void step(const PcmQueue& q, double rate) {
        const LONGLONG target = llround(analysis);
        if (!primed) {
            previous = target - hop;
            q.read(target, hop, overlap.data());
            primed = true;
        }
        // The candidate whose first half looks most like the previous frame's second half.
        const int span = 2 * search + hop;
        region.resize(static_cast<size_t>(span) * channels);
        q.read(target - search, span, region.data());
        LONGLONG best = target;
        double bestScore = -1e300;
        for (int offset = 0; offset <= 2 * search; offset += 2) {
            double dot = 0, energy = 1e-9;
            for (int i = 0; i < hop; i += 2) {
                double t = 0, x = 0;
                for (int c = 0; c < channels; c++) {
                    t += overlap[static_cast<size_t>(i) * channels + c];
                    x += region[static_cast<size_t>(offset + i) * channels + c];
                }
                dot += t * x;
                energy += x * x;
            }
            const double score = dot / std::sqrt(energy);
            if (score > bestScore) {
                bestScore = score;
                best = target - search + offset;
            }
        }
        q.read(best, 2 * hop, frame.data());
        const size_t base = fifo.size();
        fifo.resize(base + static_cast<size_t>(hop) * channels);
        for (int i = 0; i < hop; i++) {
            const double s = std::sin(3.14159265358979 * (i + 0.5) / (2.0 * hop));
            const float w = static_cast<float>(s * s);
            for (int c = 0; c < channels; c++) {
                const size_t k = static_cast<size_t>(i) * channels + c;
                fifo[base + k] = overlap[k] * (1.0f - w) + frame[k] * w;
            }
        }
        std::memcpy(overlap.data(), frame.data() + static_cast<size_t>(hop) * channels,
                    static_cast<size_t>(hop) * channels * sizeof(float));
        previous = best;
        analysis += hop * rate;
    }
};

// ---- The renderer ------------------------------------------------------------------------------

struct VideoInput {
    std::vector<BYTE> data;
    LONGLONG ptsUs;
    bool key;
    jlong token;
};

class Renderer {
public:
    Renderer(jlong rid, bool withVideo) : rid_(rid), withVideo_(withVideo) {
        effect_.Attach(new AudioEffect());
        g_live++;
    }

    ~Renderer() { release(); }

    // ---- Video ----

    std::string configureVideo(int codec, int width, int height, const std::vector<std::vector<BYTE>>& sets,
                               const std::vector<BYTE>& record) {
        {
            std::unique_lock<std::mutex> l(videoLock_);
            videoQueue_.clear();
            videoIdle_.wait(l, [&] { return !videoBusy_; });
            tearDownVideo();
        }
        if (codec < 0) return {};
        if (!device_) {
            HRESULT hr = S_OK;
            device_ = nmAcquireDevice(&hr);
            if (!device_) return "no Direct3D 11 device (" + hrText(hr) + ")";
            device_->device.As(&videoDevice_);
            device_->context.As(&videoContext_);
            if (!videoDevice_ || !videoContext_) return "no Direct3D 11 video device";
            pool_ = std::make_shared<FramePool>();
        }
        GUID subtype;
        const char* name;
        switch (codec) {
        case V_H264: subtype = MFVideoFormat_H264, name = "H.264"; break;
        case V_HEVC: subtype = MFVideoFormat_HEVC, name = "HEVC"; break;
        case V_VP8: subtype = MFVideoFormat_VP80, name = "VP8"; break;
        case V_VP9: subtype = MFVideoFormat_VP90, name = "VP9"; break;
        case V_AV1: subtype = MFVideoFormat_AV1, name = "AV1"; break;
        case V_MPEG4: subtype = MFVideoFormat_MP4V, name = "MPEG-4 Part 2"; break;
        // Decoded (once fed past its depth), but Microsoft's MPEG-2 Video Extension, the only
        // MPEG-2 MFT of current Windows, then hangs in its teardown and the process can no longer
        // exit (#1069); Media Foundation's own pipeline releases it fine. Refused until understood.
        case V_MPEG2: return "MPEG-2 is not played by the demuxed engine yet (the Video Extension hangs on release)";
        case V_VC1: subtype = MFVideoFormat_WVC1, name = "VC-1"; break;
        case V_WMV3: subtype = MFVideoFormat_WMV3, name = "VC-1"; break;
        default: return "unsupported video codec";
        }
        std::lock_guard<std::mutex> l(videoLock_);
        codec_ = codec;
        header_.clear();
        userData_.clear();
        for (const auto& set : sets) {
            static const BYTE start[4] = {0, 0, 0, 1};
            header_.insert(header_.end(), start, start + 4);
            header_.insert(header_.end(), set.begin(), set.end());
        }
        if (codec == V_MPEG4 || codec == V_MPEG2) {
            // The VOL / sequence header: out of band in the input type, and in front of each key
            // frame that does not carry it (Matroska keeps it in CodecPrivate only).
            header_ = record;
        } else if (codec == V_VC1 || codec == V_WMV3) {
            // VC-1 decoders take their configuration as user data (WMV3's STRUCT_C, WVC1's
            // sequence header and entry point).
            userData_ = record;
            if (codec == V_WMV3 && userData_.size() < 4) return "VC-1 (WMV3) without its STRUCT_C";
        }
        MFT_REGISTER_TYPE_INFO in = {MFMediaType_Video, subtype};
        IMFActivate** activates = nullptr;
        UINT32 count = 0;
        if (!nmSimulatedMissing(name)) {
            MFTEnumEx(MFT_CATEGORY_VIDEO_DECODER, MFT_ENUM_FLAG_SYNCMFT | MFT_ENUM_FLAG_LOCALMFT | MFT_ENUM_FLAG_SORTANDFILTER,
                      &in, nullptr, &activates, &count);
        }
        std::string why = std::string("no ") + name + " decoder";
        for (UINT32 i = 0; i < count && !mft_; i++) {
            for (int hardware = 1; hardware >= 0 && !mft_; hardware--) {
                ComPtr<IMFTransform> t;
                if (FAILED(activates[i]->ActivateObject(IID_PPV_ARGS(&t)))) continue;
                std::string failure;
                if (setUpDecoder(t.Get(), subtype, width, height, hardware == 1, &failure)) {
                    mft_ = t;
                    d3dDecode_ = hardware == 1;
                } else {
                    why = std::string(name) + " decoder: " + failure;
                    activates[i]->ShutdownObject();
                }
            }
        }
        for (UINT32 i = 0; i < count; i++) activates[i]->Release();
        CoTaskMemFree(activates);
        if (!mft_) {
            if (count == 0 && (codec == V_HEVC || codec == V_VP8 || codec == V_VP9 || codec == V_AV1 || codec == V_MPEG2)) {
                why += " (the codec's Video Extension is not installed)";
            }
            return why;
        }
        RTRACE("renderer %lld: video %s %dx%d, %s", static_cast<long long>(rid_), name, width, height,
               d3dDecode_ ? "DXVA" : "software");
        if (!videoThread_.joinable()) videoThread_ = std::thread([this] { videoLoop(); });
        return {};
    }

    void decodeVideo(std::vector<BYTE>&& data, LONGLONG ptsUs, bool key, jlong token) {
        std::lock_guard<std::mutex> l(videoLock_);
        videoQueue_.push_back(VideoInput{std::move(data), ptsUs, key, token});
        videoWake_.notify_all();
    }

    void flushVideo() {
        std::unique_lock<std::mutex> l(videoLock_);
        videoQueue_.clear();
        videoIdle_.wait(l, [&] { return !videoBusy_; });
        if (mft_) mft_->ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
        RTRACE("renderer %lld: flush (%zu pending)", static_cast<long long>(rid_), pending_.size());
        pending_.clear();
        discontinuity_ = true;
    }

    void present(Frame* frame, JNIEnv* e) {
        bool announce = false, drawn = false;
        HANDLE handle = nullptr;
        UINT w = frame->width, h = frame->height;
        {
            std::lock_guard<std::mutex> l(presentLock_);
            if (!released_ && device_) {
                if (!shared_ || sharedWidth_ != w || sharedHeight_ != h) {
                    shared_.Reset();
                    keyed_.Reset();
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
                    if (SUCCEEDED(device_->device->CreateTexture2D(&desc, nullptr, &shared_)) &&
                        SUCCEEDED(shared_.As(&keyed_))) {
                        sharedWidth_ = w;
                        sharedHeight_ = h;
                        ComPtr<IDXGIResource> resource;
                        if (SUCCEEDED(shared_.As(&resource))) resource->GetSharedHandle(&handle);
                        announce = handle != nullptr;
                    } else {
                        shared_.Reset();
                        keyed_.Reset();
                    }
                }
                if (keyed_ && keyed_->AcquireSync(0, 100) == S_OK) {
                    device_->context->CopyResource(shared_.Get(), frame->texture.Get());
                    keyed_->ReleaseSync(0);
                    drawn = true;
                }
            }
        }
        delete frame;
        if (!g_bridge) return;
        if (announce) {
            e->CallStaticVoidMethod(g_bridge, g_onTexture, rid_, static_cast<jlong>(reinterpret_cast<intptr_t>(handle)),
                                    static_cast<jint>(w), static_cast<jint>(h));
            nucleus_jni_clear_exception(e);
        }
        if (drawn) {
            e->CallStaticVoidMethod(g_bridge, g_onFrame, rid_);
            nucleus_jni_clear_exception(e);
        }
    }

    // ---- Audio ----

    std::string configureAudio(int codec, int rate, int channels, const std::vector<BYTE>& cookie, int delay) {
        std::lock_guard<std::mutex> l(audioLock_);
        tearDownAudioDecoder();
        if (codec < 0) return {};
        pcmInput_ = false;
        UINT32 outRate = static_cast<UINT32>(rate), outChannels = static_cast<UINT32>(channels);
        switch (codec) {
        case A_PCM_S16LE:
        case A_PCM_S16BE:
        case A_PCM_S24LE:
        case A_PCM_F32LE:
            pcmInput_ = true;
            pcmCodec_ = codec;
            break;
        case A_AC3:
        case A_EAC3:
        default: {
            std::string failure;
            if (!setUpAudioDecoder(codec, rate, channels, cookie, &failure, &outRate, &outChannels)) return failure;
            break;
        }
        }
        if (outRate == 0 || outChannels == 0) return "unknown audio format";
        inChannels_ = channels;
        trimFrames_ = delay;
        if (outRate != rate_ || outChannels != static_cast<UINT32>(queue_.channels)) {
            rate_ = outRate;
            queue_.channels = static_cast<int>(outChannels);
            queue_.clear();
            wsola_.setUp(static_cast<int>(outChannels), static_cast<int>(outRate));
            effect_->configure(outChannels, outRate);
            closeOutput();
        }
        resync_ = true;
        if (!audioThread_.joinable()) {
            audioEvent_ = CreateEventW(nullptr, FALSE, FALSE, nullptr);
            audioThread_ = std::thread([this] { audioLoop(); });
        }
        RTRACE("renderer %lld: audio codec %d -> %u Hz x%u", static_cast<long long>(rid_), codec, outRate, outChannels);
        return {};
    }

    void queueAudio(const BYTE* data, size_t size, LONGLONG ptsUs) {
        std::vector<float> pcm;
        LONGLONG startUs = ptsUs;
        {
            std::lock_guard<std::mutex> l(audioLock_);
            if (!rate_ || !queue_.channels) return;
            if (pcmInput_) {
                convertPcm(data, size, &pcm);
            } else {
                if (!amft_) return;
                decodeAudio(data, size, ptsUs, &pcm, &startUs);
            }
        }
        const int ch = queue_.channels;
        if (pcm.empty() || !ch) return;
        if (trimFrames_ > 0 && startUs == 0) {
            // The decoder's pre-roll (Opus pre-skip) is not part of the media.
            const size_t trim = (std::min)(pcm.size(), static_cast<size_t>(trimFrames_) * ch);
            pcm.erase(pcm.begin(), pcm.begin() + static_cast<std::ptrdiff_t>(trim));
            if (pcm.empty()) return;
        }
        effect_->processInPlace(pcm.data(), pcm.size());
        std::lock_guard<std::mutex> l(audioLock_);
        queue_.add(llround(static_cast<double>(startUs) * rate_ / 1e6), std::move(pcm));
    }

    void flushAudio() {
        std::lock_guard<std::mutex> l(audioLock_);
        queue_.clear();
        if (amft_) amft_->ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
        flacHeaderPending_ = !flacHeader_.empty();
        effect_->reset();
        resync_ = true;
        dropOutputBuffer();
    }

    // ---- Clock ----

    void setClock(LONGLONG us, float rate) {
        bool toggled;
        {
            std::lock_guard<std::mutex> l(clockLock_);
            toggled = (clockRate_ > 0) != (rate > 0);
            clockBaseUs_ = static_cast<double>(us);
            clockBaseQpc_ = qpcNow();
            clockRate_ = rate > 0 ? rate : 0;
        }
        std::lock_guard<std::mutex> l(audioLock_);
        resync_ = true;
        // A pause is silent at once, not once the device played what it holds; a start plays its
        // first sound at once, not after the silence the device holds.
        if (toggled) dropOutputBuffer();
    }

    LONGLONG clockUs() {
        std::lock_guard<std::mutex> l(clockLock_);
        return llround(clockAt(qpcNow()));
    }

    void setVolume(float v) { volume_ = v; }

    // The frame last presented, read back: 0xAARRGGBB pixels.
    bool capture(std::vector<int32_t>* pixels, UINT* w, UINT* h) {
        std::lock_guard<std::mutex> l(presentLock_);
        if (released_ || !device_ || !shared_) return false;
        return nmReadBack(device_->device.Get(), device_->context.Get(), shared_.Get(), keyed_.Get(), pixels, w, h);
    }

    void setPreservesPitch(bool p) { preservesPitch_ = p; }

    void setEffects(float gainDb, std::vector<std::pair<float, float>> bands) { effect_->setEffects(gainDb, std::move(bands)); }

    float level() const { return effect_->levelDb(); }

    void release() {
        if (released_.exchange(true)) return;
        {
            std::unique_lock<std::mutex> l(videoLock_);
            videoStop_ = true;
            videoQueue_.clear();
            videoWake_.notify_all();
        }
        if (videoThread_.joinable()) videoThread_.join();
        {
            std::lock_guard<std::mutex> l(videoLock_);
            tearDownVideo();
        }
        audioStop_ = true;
        if (audioEvent_) SetEvent(audioEvent_);
        if (audioThread_.joinable()) audioThread_.join();
        {
            std::lock_guard<std::mutex> l(audioLock_);
            closeOutput();
            tearDownAudioDecoder();
            queue_.clear();
        }
        if (audioEvent_) CloseHandle(audioEvent_);
        audioEvent_ = nullptr;
        {
            std::lock_guard<std::mutex> l(presentLock_);
            keyed_.Reset();
            shared_.Reset();
        }
        g_live--;
    }

    const jlong rid_;

private:
    // ---- Video decoding (videoLock_ held, the decoding thread idle) ----

    bool setUpDecoder(IMFTransform* t, REFGUID subtype, int width, int height, bool hardware, std::string* failure) {
        ComPtr<IMFAttributes> attributes;
        if (SUCCEEDED(t->GetAttributes(&attributes)) && attributes) {
            // Each frame as soon as it is decoded: the session counts the samples in flight.
            attributes->SetUINT32(MF_LOW_LATENCY, TRUE);
            if (hardware && !MFGetAttributeUINT32(attributes.Get(), MF_SA_D3D11_AWARE, FALSE)) {
                *failure = "not Direct3D 11 aware";
                return false;
            }
        } else if (hardware) {
            *failure = "no attributes";
            return false;
        }
        HRESULT hr = S_OK;
        if (hardware) {
            hr = t->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, reinterpret_cast<ULONG_PTR>(device_->manager.Get()));
            if (FAILED(hr)) {
                *failure = "DXVA refused (" + hrText(hr) + ")";
                return false;
            }
        }
        ComPtr<IMFMediaType> type;
        hr = MFCreateMediaType(&type);
        if (SUCCEEDED(hr)) hr = type->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
        if (SUCCEEDED(hr)) hr = type->SetGUID(MF_MT_SUBTYPE, subtype);
        if (SUCCEEDED(hr) && width > 0 && height > 0) {
            hr = MFSetAttributeSize(type.Get(), MF_MT_FRAME_SIZE, static_cast<UINT32>(width), static_cast<UINT32>(height));
        }
        if (SUCCEEDED(hr)) hr = type->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
        if (SUCCEEDED(hr) && !header_.empty()) {
            hr = type->SetBlob(MF_MT_MPEG_SEQUENCE_HEADER, header_.data(), static_cast<UINT32>(header_.size()));
        }
        if (SUCCEEDED(hr) && !userData_.empty()) {
            hr = type->SetBlob(MF_MT_USER_DATA, userData_.data(), static_cast<UINT32>(userData_.size()));
        }
        if (SUCCEEDED(hr)) hr = t->SetInputType(0, type.Get(), 0);
        if (FAILED(hr)) {
            *failure = "input type refused (" + hrText(hr) + ")";
            if (hardware) t->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, 0);
            return false;
        }
        if (!chooseOutputType(t, failure)) {
            if (hardware) t->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, 0);
            return false;
        }
        t->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
        t->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
        return true;
    }

    // NV12 (P010 for 10-bit), and the picture's size and colours from it.
    bool chooseOutputType(IMFTransform* t, std::string* failure) {
        ComPtr<IMFMediaType> chosen;
        for (DWORD i = 0;; i++) {
            ComPtr<IMFMediaType> type;
            if (FAILED(t->GetOutputAvailableType(0, i, &type))) break;
            GUID sub = GUID_NULL;
            type->GetGUID(MF_MT_SUBTYPE, &sub);
            if (sub == MFVideoFormat_NV12 || (sub == MFVideoFormat_P010 && d3dCandidate(t))) {
                chosen = type;
                break;
            }
        }
        if (!chosen) {
            *failure = "no NV12 output";
            return false;
        }
        const HRESULT hr = t->SetOutputType(0, chosen.Get(), 0);
        if (FAILED(hr)) {
            *failure = "output type refused (" + hrText(hr) + ")";
            return false;
        }
        chosen->GetGUID(MF_MT_SUBTYPE, &outSubtype_);
        UINT32 w = 0, h = 0;
        MFGetAttributeSize(chosen.Get(), MF_MT_FRAME_SIZE, &w, &h);
        codedWidth_ = w;
        codedHeight_ = h;
        const UINT32 stride = MFGetAttributeUINT32(chosen.Get(), MF_MT_DEFAULT_STRIDE, w);
        defaultStride_ = static_cast<LONG>(static_cast<INT32>(stride));
        if (defaultStride_ < static_cast<LONG>(w)) defaultStride_ = static_cast<LONG>(w);
        MFVideoArea area = {};
        UINT32 size = 0;
        if (SUCCEEDED(chosen->GetBlob(MF_MT_MINIMUM_DISPLAY_APERTURE, reinterpret_cast<UINT8*>(&area), sizeof area,
                                      &size)) ||
            SUCCEEDED(chosen->GetBlob(MF_MT_GEOMETRIC_APERTURE, reinterpret_cast<UINT8*>(&area), sizeof area, &size))) {
            crop_ = {area.OffsetX.value, area.OffsetY.value, area.OffsetX.value + static_cast<LONG>(area.Area.cx),
                     area.OffsetY.value + static_cast<LONG>(area.Area.cy)};
        } else {
            crop_ = {0, 0, static_cast<LONG>(w), static_cast<LONG>(h)};
        }
        if (crop_.right <= crop_.left || crop_.bottom <= crop_.top || crop_.right > static_cast<LONG>(w) ||
            crop_.bottom > static_cast<LONG>(h)) {
            crop_ = {0, 0, static_cast<LONG>(w), static_cast<LONG>(h)};
        }
        const UINT32 matrix = MFGetAttributeUINT32(chosen.Get(), MF_MT_YUV_MATRIX, MFVideoTransferMatrix_Unknown);
        bt709_ = matrix == MFVideoTransferMatrix_BT709 ||
                 (matrix != MFVideoTransferMatrix_BT601 && (crop_.bottom - crop_.top) >= 720);
        fullRange_ = MFGetAttributeUINT32(chosen.Get(), MF_MT_VIDEO_NOMINAL_RANGE, MFNominalRange_16_235) ==
                     MFNominalRange_0_255;
        processor_.Reset();  // sizes may have changed
        return true;
    }

    bool d3dCandidate(IMFTransform* t) {
        ComPtr<IMFAttributes> a;
        return SUCCEEDED(t->GetAttributes(&a)) && a && MFGetAttributeUINT32(a.Get(), MF_SA_D3D11_AWARE, FALSE);
    }

    void tearDownVideo() {
        if (mft_) {
            mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
            if (d3dDecode_) mft_->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, 0);
            ComPtr<IMFShutdown> shutdown;
            if (SUCCEEDED(mft_.As(&shutdown))) shutdown->Shutdown();
        }
        mft_.Reset();
        processor_.Reset();
        processorEnum_.Reset();
        upload_.Reset();
        staging_.Reset();
        pending_.clear();
        codec_ = -1;
    }

    void videoLoop() {
        for (;;) {
            VideoInput input;
            {
                std::unique_lock<std::mutex> l(videoLock_);
                videoWake_.wait(l, [&] { return videoStop_ || !videoQueue_.empty(); });
                if (videoStop_) break;
                input = std::move(videoQueue_.front());
                videoQueue_.pop_front();
                videoBusy_ = true;
            }
            std::vector<Decoded> out;
            decodeOne(input, &out);
            // Into the JVM outside the lock, still busy: a flush returns once these are delivered.
            deliver(out);
            {
                std::lock_guard<std::mutex> l(videoLock_);
                videoBusy_ = false;
                videoIdle_.notify_all();
            }
        }
        {
            std::lock_guard<std::mutex> l(videoLock_);
            videoBusy_ = false;
            videoIdle_.notify_all();
        }
        nmDetach();
    }

    struct Decoded {
        Frame* frame;  // null: failed
        LONGLONG ptsUs;
        jlong token;
        std::string error;
    };

    void deliver(std::vector<Decoded>& out) {
        if (out.empty()) return;
        JNIEnv* e = nmEnv();
        for (Decoded& d : out) {
            if (!e || !g_bridge || released_) {
                delete d.frame;
                continue;
            }
            if (d.frame) {
                e->CallStaticVoidMethod(g_bridge, g_onFrameDecoded, rid_, static_cast<jlong>(reinterpret_cast<intptr_t>(d.frame)),
                                        static_cast<jlong>(d.ptsUs), d.token);
            } else {
                jstring m = e->NewStringUTF(d.error.c_str());
                e->CallStaticVoidMethod(g_bridge, g_onDecodeFailed, rid_, d.token, m);
                if (m) e->DeleteLocalRef(m);
            }
            nucleus_jni_clear_exception(e);
        }
    }

    // The decoding thread; mft_ is only replaced while it is idle.
    void decodeOne(VideoInput& in, std::vector<Decoded>* out) {
        IMFTransform* t = mft_.Get();
        if (!t) {
            out->push_back({nullptr, in.ptsUs, in.token, "no video decoder"});
            return;
        }
        std::vector<BYTE>& data = in.data;
        const bool nal = codec_ == V_H264 || codec_ == V_HEVC;
        if (nal) {
            // 4-byte NAL lengths to Annex B start codes (same size), parameter sets before key frames.
            size_t at = 0;
            while (at + 4 <= data.size()) {
                const size_t n = (static_cast<size_t>(data[at]) << 24) | (static_cast<size_t>(data[at + 1]) << 16) |
                                 (static_cast<size_t>(data[at + 2]) << 8) | data[at + 3];
                data[at] = data[at + 1] = data[at + 2] = 0;
                data[at + 3] = 1;
                at += 4 + n;
            }
            if (in.key && !header_.empty()) insertParameterSets(data);
        } else if (in.key && !header_.empty() && (codec_ == V_MPEG4 || codec_ == V_MPEG2) &&
                   (data.size() < header_.size() || !std::equal(header_.begin(), header_.end(), data.begin()))) {
            // A key frame without its sequence / VOL header: the decoder restarts from it after a flush.
            data.insert(data.begin(), header_.begin(), header_.end());
        }
        ComPtr<IMFMediaBuffer> buffer;
        ComPtr<IMFSample> sample;
        HRESULT hr = MFCreateMemoryBuffer(static_cast<DWORD>(data.size()), &buffer);
        BYTE* bytes = nullptr;
        if (SUCCEEDED(hr)) hr = buffer->Lock(&bytes, nullptr, nullptr);
        if (SUCCEEDED(hr)) {
            std::memcpy(bytes, data.data(), data.size());
            buffer->Unlock();
            hr = buffer->SetCurrentLength(static_cast<DWORD>(data.size()));
        }
        if (SUCCEEDED(hr)) hr = MFCreateSample(&sample);
        if (SUCCEEDED(hr)) hr = sample->AddBuffer(buffer.Get());
        if (SUCCEEDED(hr)) hr = sample->SetSampleTime(in.ptsUs * 10);
        if (SUCCEEDED(hr) && in.key) sample->SetUINT32(MFSampleExtension_CleanPoint, TRUE);
        // The first sample after a flush starts a new run, as Media Foundation's sources mark it.
        if (SUCCEEDED(hr) && discontinuity_) sample->SetUINT32(MFSampleExtension_Discontinuity, TRUE);
        discontinuity_ = false;
        if (FAILED(hr)) {
            out->push_back({nullptr, in.ptsUs, in.token, "sample: " + hrText(hr)});
            return;
        }
        pending_.push_back({in.ptsUs, in.token});
        lastToken_ = in.token;
        RTRACE("renderer %lld: in %lld key=%d token=%lld", static_cast<long long>(rid_), in.ptsUs, in.key ? 1 : 0,
               static_cast<long long>(in.token));
        hr = t->ProcessInput(0, sample.Get(), 0);
        if (hr == MF_E_NOTACCEPTING) {
            drainOutputs(out);
            hr = t->ProcessInput(0, sample.Get(), 0);
        }
        if (FAILED(hr)) {
            pending_.pop_back();
            out->push_back({nullptr, in.ptsUs, in.token, "decode: " + hrText(hr)});
            return;
        }
        drainOutputs(out);
    }

    // The parameter sets before a key frame that carries none, after its access unit delimiter:
    // the delimiter starts the access unit, and a decoder reading sets ahead of it sees an empty
    // access unit (Microsoft's H.264 decoder then never outputs that IDR after a flush).
    void insertParameterSets(std::vector<BYTE>& data) {
        size_t at = 0, insertAt = 0;
        while (at + 4 < data.size()) {
            const BYTE header = data[at + 4];
            const int type = codec_ == V_H264 ? (header & 0x1F) : ((header >> 1) & 0x3F);
            const bool delimiter = codec_ == V_H264 ? type == 9 : type == 35;
            const bool parameterSet = codec_ == V_H264 ? (type == 7 || type == 8) : (type >= 32 && type <= 34);
            if (parameterSet) return;
            // The next start code (every NAL unit has one now).
            size_t next = at + 4;
            while (next + 3 < data.size() && !(data[next] == 0 && data[next + 1] == 0 && data[next + 2] == 0 && data[next + 3] == 1)) next++;
            if (next + 3 >= data.size()) next = data.size();
            if (delimiter) insertAt = next;
            else break;
            at = next;
        }
        data.insert(data.begin() + static_cast<std::ptrdiff_t>(insertAt), header_.begin(), header_.end());
    }

    void drainOutputs(std::vector<Decoded>* out) {
        IMFTransform* t = mft_.Get();
        for (int guard = 0; guard < 64; guard++) {
            MFT_OUTPUT_STREAM_INFO info = {};
            if (FAILED(t->GetOutputStreamInfo(0, &info))) return;
            const bool provides = info.dwFlags & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES);
            ComPtr<IMFSample> own;
            if (!provides) {
                ComPtr<IMFMediaBuffer> b;
                if (FAILED(MFCreateMemoryBuffer((std::max)(info.cbSize, 1ul), &b)) || FAILED(MFCreateSample(&own)) ||
                    FAILED(own->AddBuffer(b.Get()))) {
                    return;
                }
            }
            MFT_OUTPUT_DATA_BUFFER buffer = {};
            buffer.pSample = own.Get();
            DWORD status = 0;
            const HRESULT hr = t->ProcessOutput(0, 1, &buffer, &status);
            if (buffer.pEvents) buffer.pEvents->Release();
            ComPtr<IMFSample> got;
            if (provides) got.Attach(buffer.pSample);
            else got = own;
            if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) return;
            if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
                std::string failure;
                if (!chooseOutputType(t, &failure)) {
                    RTRACE("renderer %lld: stream change: %s", static_cast<long long>(rid_), failure.c_str());
                    return;
                }
                continue;
            }
            if (FAILED(hr) || !got) {
                RTRACE("renderer %lld: ProcessOutput %s", static_cast<long long>(rid_), hrText(hr).c_str());
                return;
            }
            LONGLONG time = 0;
            const bool timed = SUCCEEDED(got->GetSampleTime(&time));
            LONGLONG pts = timed ? time / 10 : (pending_.empty() ? 0 : pending_.front().first);
            jlong token = lastToken_;
            // The sample it came from: the session matches frames by their exact presentation time.
            auto match = std::find_if(pending_.begin(), pending_.end(),
                                      [&](const std::pair<LONGLONG, jlong>& p) { return std::llabs(p.first - pts) <= 1; });
            if (match != pending_.end()) {
                pts = match->first;
                token = match->second;
                // Samples far older than this frame produced none (dropped by the decoder): the
                // session must not wait for them.
                const auto index = match - pending_.begin();
                if (index > 8) {
                    for (auto it = pending_.begin(); it != pending_.begin() + (index - 8); ++it) {
                        if (it->first < pts) out->push_back({nullptr, it->first, it->second, "no frame decoded"});
                    }
                    pending_.erase(pending_.begin(), pending_.begin() + (index - 8));
                }
                pending_.erase(std::find_if(pending_.begin(), pending_.end(),
                                            [&](const std::pair<LONGLONG, jlong>& p) { return p.first == pts; }));
            }
            RTRACE("renderer %lld: out %lld (decoder %lld) token=%lld", static_cast<long long>(rid_), pts,
                   timed ? time / 10 : -1LL, static_cast<long long>(token));
            Frame* frame = convert(got.Get());
            if (frame) out->push_back({frame, pts, token, {}});
            else out->push_back({nullptr, pts, token, "frame conversion failed"});
        }
    }

    bool ensureProcessor() {
        const UINT outW = static_cast<UINT>(crop_.right - crop_.left), outH = static_cast<UINT>(crop_.bottom - crop_.top);
        if (processor_ && processorIn_.cx == static_cast<LONG>(codedWidth_) &&
            processorIn_.cy == static_cast<LONG>(codedHeight_)) {
            return true;
        }
        processor_.Reset();
        processorEnum_.Reset();
        D3D11_VIDEO_PROCESSOR_CONTENT_DESC desc = {};
        desc.InputFrameFormat = D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE;
        desc.InputFrameRate = {30, 1};
        desc.InputWidth = codedWidth_;
        desc.InputHeight = codedHeight_;
        desc.OutputFrameRate = {30, 1};
        desc.OutputWidth = outW;
        desc.OutputHeight = outH;
        desc.Usage = D3D11_VIDEO_USAGE_PLAYBACK_NORMAL;
        if (FAILED(videoDevice_->CreateVideoProcessorEnumerator(&desc, &processorEnum_))) return false;
        UINT flags = 0;
        if (FAILED(processorEnum_->CheckVideoProcessorFormat(DXGI_FORMAT_R8G8B8A8_UNORM, &flags)) ||
            !(flags & D3D11_VIDEO_PROCESSOR_FORMAT_SUPPORT_OUTPUT)) {
            RTRACE("renderer %lld: the video processor cannot output RGBA", static_cast<long long>(rid_));
            processorEnum_.Reset();
            return false;
        }
        if (FAILED(videoDevice_->CreateVideoProcessor(processorEnum_.Get(), 0, &processor_))) {
            processorEnum_.Reset();
            return false;
        }
        ID3D11VideoProcessor* vp = processor_.Get();
        videoContext_->VideoProcessorSetStreamFrameFormat(vp, 0, D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE);
        videoContext_->VideoProcessorSetStreamAutoProcessingMode(vp, 0, FALSE);
        videoContext_->VideoProcessorSetStreamSourceRect(vp, 0, TRUE, &crop_);
        const RECT target = {0, 0, static_cast<LONG>(outW), static_cast<LONG>(outH)};
        videoContext_->VideoProcessorSetStreamDestRect(vp, 0, TRUE, &target);
        videoContext_->VideoProcessorSetOutputTargetRect(vp, TRUE, &target);
        D3D11_VIDEO_PROCESSOR_COLOR_SPACE in = {};
        in.YCbCr_Matrix = bt709_ ? 1 : 0;
        in.Nominal_Range = fullRange_ ? D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_0_255 : D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_16_235;
        videoContext_->VideoProcessorSetStreamColorSpace(vp, 0, &in);
        D3D11_VIDEO_PROCESSOR_COLOR_SPACE outSpace = {};
        outSpace.RGB_Range = 0;  // full range
        videoContext_->VideoProcessorSetOutputColorSpace(vp, &outSpace);
        processorIn_ = {static_cast<LONG>(codedWidth_), static_cast<LONG>(codedHeight_)};
        return true;
    }

    // A software decoder's NV12 picture, uploaded into a decoder-bindable texture.
    ID3D11Texture2D* upload(IMFMediaBuffer* buffer) {
        if (outSubtype_ != MFVideoFormat_NV12) return nullptr;
        D3D11_TEXTURE2D_DESC desc = {};
        if (staging_) staging_->GetDesc(&desc);
        if (!staging_ || desc.Width != codedWidth_ || desc.Height != codedHeight_) {
            staging_.Reset();
            upload_.Reset();
            desc = {};
            desc.Width = codedWidth_;
            desc.Height = codedHeight_;
            desc.MipLevels = 1;
            desc.ArraySize = 1;
            desc.Format = DXGI_FORMAT_NV12;
            desc.SampleDesc.Count = 1;
            desc.Usage = D3D11_USAGE_STAGING;
            desc.CPUAccessFlags = D3D11_CPU_ACCESS_WRITE;
            if (FAILED(device_->device->CreateTexture2D(&desc, nullptr, &staging_))) return nullptr;
            desc.Usage = D3D11_USAGE_DEFAULT;
            desc.CPUAccessFlags = 0;
            desc.BindFlags = D3D11_BIND_DECODER;
            if (FAILED(device_->device->CreateTexture2D(&desc, nullptr, &upload_))) {
                staging_.Reset();
                return nullptr;
            }
        }
        BYTE* src = nullptr;
        LONG pitch = 0;
        ComPtr<IMF2DBuffer> twoD;
        bool locked2d = false;
        DWORD length = 0;
        if (SUCCEEDED(buffer->QueryInterface(IID_PPV_ARGS(&twoD))) && SUCCEEDED(twoD->Lock2D(&src, &pitch))) {
            locked2d = true;
        } else if (SUCCEEDED(buffer->Lock(&src, nullptr, &length))) {
            pitch = defaultStride_;
            if (static_cast<size_t>(pitch) * (codedHeight_ + codedHeight_ / 2) > length) {
                buffer->Unlock();
                return nullptr;
            }
        } else {
            return nullptr;
        }
        D3D11_MAPPED_SUBRESOURCE mapped = {};
        bool ok = false;
        if (pitch > 0 && SUCCEEDED(device_->context->Map(staging_.Get(), 0, D3D11_MAP_WRITE, 0, &mapped))) {
            BYTE* dst = static_cast<BYTE*>(mapped.pData);
            const UINT rows = codedHeight_ + codedHeight_ / 2;  // Y, then interleaved UV
            for (UINT y = 0; y < rows; y++) {
                std::memcpy(dst + static_cast<size_t>(y) * mapped.RowPitch, src + static_cast<size_t>(y) * pitch, codedWidth_);
            }
            device_->context->Unmap(staging_.Get(), 0);
            device_->context->CopyResource(upload_.Get(), staging_.Get());
            ok = true;
        }
        if (locked2d) twoD->Unlock2D();
        else buffer->Unlock();
        return ok ? upload_.Get() : nullptr;
    }

    Frame* convert(IMFSample* sample) {
        ComPtr<IMFMediaBuffer> buffer;
        if (FAILED(sample->GetBufferByIndex(0, &buffer))) return nullptr;
        ComPtr<ID3D11Texture2D> source;
        UINT slice = 0;
        ComPtr<IMFDXGIBuffer> dxgi;
        if (SUCCEEDED(buffer.As(&dxgi))) {
            if (FAILED(dxgi->GetResource(IID_PPV_ARGS(&source)))) return nullptr;
            dxgi->GetSubresourceIndex(&slice);
        } else {
            source = upload(buffer.Get());
            if (!source) return nullptr;
        }
        if (!ensureProcessor()) return nullptr;
        const UINT w = static_cast<UINT>(crop_.right - crop_.left), h = static_cast<UINT>(crop_.bottom - crop_.top);
        ComPtr<ID3D11Texture2D> target = pool_->take(device_->device.Get(), w, h);
        if (!target) return nullptr;
        D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC inDesc = {};
        inDesc.ViewDimension = D3D11_VPIV_DIMENSION_TEXTURE2D;
        inDesc.Texture2D.ArraySlice = slice;
        ComPtr<ID3D11VideoProcessorInputView> inView;
        D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC outDesc = {};
        outDesc.ViewDimension = D3D11_VPOV_DIMENSION_TEXTURE2D;
        ComPtr<ID3D11VideoProcessorOutputView> outView;
        HRESULT hr = videoDevice_->CreateVideoProcessorInputView(source.Get(), processorEnum_.Get(), &inDesc, &inView);
        if (SUCCEEDED(hr)) hr = videoDevice_->CreateVideoProcessorOutputView(target.Get(), processorEnum_.Get(), &outDesc, &outView);
        if (SUCCEEDED(hr)) {
            D3D11_VIDEO_PROCESSOR_STREAM stream = {};
            stream.Enable = TRUE;
            stream.pInputSurface = inView.Get();
            hr = videoContext_->VideoProcessorBlt(processor_.Get(), outView.Get(), 0, 1, &stream);
        }
        if (FAILED(hr)) {
            RTRACE("renderer %lld: video processor %s", static_cast<long long>(rid_), hrText(hr).c_str());
            return nullptr;
        }
        Frame* f = new Frame();
        f->texture = std::move(target);
        f->width = w;
        f->height = h;
        f->pool = pool_;
        return f;
    }

    // ---- Audio decoding (audioLock_ held) ----

    bool setUpAudioDecoder(int codec, int rate, int channels, const std::vector<BYTE>& cookie, std::string* failure,
                           UINT32* outRate, UINT32* outChannels) {
        GUID subtype;
        switch (codec) {
        case A_AAC: subtype = MFAudioFormat_AAC; break;
        case A_MP3: subtype = MFAudioFormat_MP3; break;
        case A_OPUS: subtype = MFAudioFormat_Opus; break;
        case A_FLAC: subtype = MFAudioFormat_FLAC; break;
        case A_VORBIS: subtype = MFAudioFormat_Vorbis; break;
        case A_AC3: subtype = MFAudioFormat_Dolby_AC3; break;
        case A_EAC3: subtype = MFAudioFormat_Dolby_DDPlus; break;
        default: *failure = "unsupported audio codec"; return false;
        }
        // The configuration in the form Windows' own media sources give it.
        std::vector<BYTE> userData;
        std::vector<BYTE> flacInfo;
        if (codec == A_AAC) {
            // HEAACWAVEINFO after its WAVEFORMATEX: raw payloads, profile unknown, then the AudioSpecificConfig.
            userData = {0, 0, 0xFE, 0, 0, 0, 0, 0, 0, 0, 0, 0};
            userData.insert(userData.end(), cookie.begin(), cookie.end());
        } else if (codec == A_OPUS || codec == A_VORBIS) {
            userData = cookie;  // OpusHead; Vorbis identification + setup headers
        } else if (codec == A_FLAC && cookie.size() >= 8 + 34) {
            flacInfo.assign(cookie.begin() + 4, cookie.end());  // metadata blocks after "fLaC"
        }
        // Windows' FLAC decoder parses a byte stream, as its FLAC source delivers it: the stream
        // header first ("fLaC" + metadata blocks), then frames. Without the header it never
        // returns from its second ProcessOutput.
        flacHeader_ = codec == A_FLAC ? cookie : std::vector<BYTE>();
        flacHeaderPending_ = !flacHeader_.empty();
        MFT_REGISTER_TYPE_INFO in = {MFMediaType_Audio, subtype};
        IMFActivate** activates = nullptr;
        UINT32 count = 0;
        if (!nmSimulatedMissing(audioName(codec))) {
            MFTEnumEx(MFT_CATEGORY_AUDIO_DECODER, MFT_ENUM_FLAG_SYNCMFT | MFT_ENUM_FLAG_LOCALMFT | MFT_ENUM_FLAG_SORTANDFILTER,
                      &in, nullptr, &activates, &count);
        }
        *failure = codec == A_VORBIS ? "no Vorbis decoder (Windows needs the Web Media Extensions)" : "no decoder for this audio";
        for (UINT32 i = 0; i < count && !amft_; i++) {
            ComPtr<IMFTransform> t;
            if (FAILED(activates[i]->ActivateObject(IID_PPV_ARGS(&t)))) continue;
            ComPtr<IMFMediaType> type;
            HRESULT hr = MFCreateMediaType(&type);
            if (SUCCEEDED(hr)) hr = type->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Audio);
            if (SUCCEEDED(hr)) hr = type->SetGUID(MF_MT_SUBTYPE, subtype);
            if (SUCCEEDED(hr)) hr = type->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, codec == A_OPUS ? 48000 : rate);
            if (SUCCEEDED(hr)) hr = type->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS, channels);
            if (SUCCEEDED(hr) && codec == A_AAC) {
                type->SetUINT32(MF_MT_AAC_PAYLOAD_TYPE, 0);
                type->SetUINT32(MF_MT_AAC_AUDIO_PROFILE_LEVEL_INDICATION, 0xFE);
            }
            if (SUCCEEDED(hr) && !userData.empty()) hr = type->SetBlob(MF_MT_USER_DATA, userData.data(), static_cast<UINT32>(userData.size()));
            if (SUCCEEDED(hr) && !flacInfo.empty()) {
                // Windows' FLAC source: the STREAMINFO block (header included) as user data.
                const size_t n = (std::min<size_t>)(flacInfo.size(), 4 + 34);
                hr = type->SetBlob(MF_MT_USER_DATA, flacInfo.data(), static_cast<UINT32>(n));
                if (cookie.size() >= 8 + 14) {
                    const BYTE* si = cookie.data() + 8;
                    type->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, static_cast<UINT32>(((si[12] & 1) << 4 | si[13] >> 4) + 1));
                }
            }
            if (SUCCEEDED(hr)) hr = t->SetInputType(0, type.Get(), 0);
            if (FAILED(hr)) {
                *failure = "audio decoder refused the format (" + hrText(hr) + ")";
                activates[i]->ShutdownObject();
                continue;
            }
            if (!chooseAudioOutput(t.Get())) {
                *failure = "the audio decoder outputs no PCM";
                activates[i]->ShutdownObject();
                continue;
            }
            *outRate = outRate_;
            *outChannels = outChannels_;
            t->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
            t->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
            amft_ = t;
        }
        for (UINT32 i = 0; i < count; i++) activates[i]->Release();
        CoTaskMemFree(activates);
        return amft_ != nullptr;
    }

    // Float out, else integer PCM (converted here).
    bool chooseAudioOutput(IMFTransform* t) {
        for (int pass = 0; pass < 2; pass++) {
            for (DWORD k = 0;; k++) {
                ComPtr<IMFMediaType> o;
                if (FAILED(t->GetOutputAvailableType(0, k, &o))) break;
                GUID sub = GUID_NULL;
                o->GetGUID(MF_MT_SUBTYPE, &sub);
                if (sub != (pass == 0 ? MFAudioFormat_Float : MFAudioFormat_PCM) || FAILED(t->SetOutputType(0, o.Get(), 0))) continue;
                outFloat_ = sub == MFAudioFormat_Float;
                outBits_ = MFGetAttributeUINT32(o.Get(), MF_MT_AUDIO_BITS_PER_SAMPLE, outFloat_ ? 32 : 16);
                const UINT32 rate = MFGetAttributeUINT32(o.Get(), MF_MT_AUDIO_SAMPLES_PER_SECOND, 0);
                const UINT32 channels = MFGetAttributeUINT32(o.Get(), MF_MT_AUDIO_NUM_CHANNELS, 0);
                if (amft_ && (rate != outRate_ || channels != outChannels_))
                    RTRACE("renderer %lld: audio output changed to %u Hz x%u", static_cast<long long>(rid_), rate, channels);
                outRate_ = rate;
                outChannels_ = channels;
                return true;
            }
        }
        return false;
    }

    void tearDownAudioDecoder() {
        if (amft_) {
            amft_->ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
            ComPtr<IMFShutdown> shutdown;
            if (SUCCEEDED(amft_.As(&shutdown))) shutdown->Shutdown();
        }
        amft_.Reset();
    }

    void convertPcm(const BYTE* data, size_t size, std::vector<float>* out) {
        const int ch = (std::max)(inChannels_, 1);
        switch (pcmCodec_) {
        case A_PCM_F32LE: {
            const size_t n = size / 4 / ch * ch;
            out->resize(n);
            std::memcpy(out->data(), data, n * 4);
            break;
        }
        case A_PCM_S24LE: {
            const size_t n = size / 3 / ch * ch;
            out->resize(n);
            for (size_t i = 0; i < n; i++) {
                const int32_t v = static_cast<int32_t>((static_cast<uint32_t>(data[3 * i]) << 8) |
                                                       (static_cast<uint32_t>(data[3 * i + 1]) << 16) |
                                                       (static_cast<uint32_t>(data[3 * i + 2]) << 24)) >> 8;
                (*out)[i] = static_cast<float>(v / 8388608.0);
            }
            break;
        }
        default: {
            const bool big = pcmCodec_ == A_PCM_S16BE;
            const size_t n = size / 2 / ch * ch;
            out->resize(n);
            for (size_t i = 0; i < n; i++) {
                const BYTE a = data[2 * i], b = data[2 * i + 1];
                const int16_t v = static_cast<int16_t>(big ? (a << 8 | b) : (b << 8 | a));
                (*out)[i] = v / 32768.0f;
            }
            break;
        }
        }
    }

    void decodeAudio(const BYTE* data, size_t size, LONGLONG ptsUs, std::vector<float>* pcm, LONGLONG* startUs) {
        std::vector<BYTE> withHeader;
        if (flacHeaderPending_) {
            flacHeaderPending_ = false;
            withHeader.reserve(flacHeader_.size() + size);
            withHeader.insert(withHeader.end(), flacHeader_.begin(), flacHeader_.end());
            withHeader.insert(withHeader.end(), data, data + size);
            data = withHeader.data();
            size = withHeader.size();
        }
        ComPtr<IMFMediaBuffer> buffer;
        ComPtr<IMFSample> sample;
        HRESULT hr = MFCreateMemoryBuffer(static_cast<DWORD>(size), &buffer);
        BYTE* bytes = nullptr;
        if (SUCCEEDED(hr)) hr = buffer->Lock(&bytes, nullptr, nullptr);
        if (SUCCEEDED(hr)) {
            std::memcpy(bytes, data, size);
            buffer->Unlock();
            hr = buffer->SetCurrentLength(static_cast<DWORD>(size));
        }
        if (SUCCEEDED(hr)) hr = MFCreateSample(&sample);
        if (SUCCEEDED(hr)) hr = sample->AddBuffer(buffer.Get());
        if (SUCCEEDED(hr)) hr = sample->SetSampleTime(ptsUs * 10);
        if (FAILED(hr)) return;
        hr = amft_->ProcessInput(0, sample.Get(), 0);
        if (hr == MF_E_NOTACCEPTING) {
            drainAudio(pcm, startUs);
            hr = amft_->ProcessInput(0, sample.Get(), 0);
        }
        if (FAILED(hr)) {
            RTRACE("renderer %lld: audio decode %s", static_cast<long long>(rid_), hrText(hr).c_str());
            return;
        }
        drainAudio(pcm, startUs);
    }

    void drainAudio(std::vector<float>* pcm, LONGLONG* startUs) {
        bool first = pcm->empty();
        for (int guard = 0; guard < 64; guard++) {
            MFT_OUTPUT_STREAM_INFO info = {};
            if (FAILED(amft_->GetOutputStreamInfo(0, &info))) return;
            const bool provides = info.dwFlags & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES);
            ComPtr<IMFSample> own;
            if (!provides) {
                ComPtr<IMFMediaBuffer> b;
                const DWORD size = (std::max)(info.cbSize, static_cast<DWORD>(65536 * 8));
                if (FAILED(MFCreateMemoryBuffer(size, &b)) || FAILED(MFCreateSample(&own)) || FAILED(own->AddBuffer(b.Get()))) return;
            }
            MFT_OUTPUT_DATA_BUFFER out = {};
            out.pSample = own.Get();
            DWORD status = 0;
            const HRESULT hr = amft_->ProcessOutput(0, 1, &out, &status);
            if (out.pEvents) out.pEvents->Release();
            ComPtr<IMFSample> got;
            if (provides) got.Attach(out.pSample);
            else got = own;
            if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
                // The decoder read the stream's real format (FLAC's decoder does before its first output).
                if (!chooseAudioOutput(amft_.Get())) return;
                continue;
            }
            if (FAILED(hr) || !got) {
                if (hr != MF_E_TRANSFORM_NEED_MORE_INPUT) RTRACE("renderer %lld: audio output %s", static_cast<long long>(rid_), hrText(hr).c_str());
                return;
            }
            LONGLONG time = 0;
            if (first && SUCCEEDED(got->GetSampleTime(&time))) *startUs = time / 10;
            first = false;
            ComPtr<IMFMediaBuffer> b;
            if (FAILED(got->ConvertToContiguousBuffer(&b))) continue;
            BYTE* d = nullptr;
            DWORD length = 0;
            if (FAILED(b->Lock(&d, nullptr, &length))) continue;
            const size_t base = pcm->size();
            if (outFloat_) {
                pcm->resize(base + length / 4);
                std::memcpy(pcm->data() + base, d, length / 4 * 4);
            } else if (outBits_ == 16) {
                pcm->resize(base + length / 2);
                const int16_t* s = reinterpret_cast<const int16_t*>(d);
                for (size_t i = 0; i < length / 2; i++) (*pcm)[base + i] = s[i] / 32768.0f;
            } else if (outBits_ == 24) {
                pcm->resize(base + length / 3);
                for (size_t i = 0; i < length / 3; i++) {
                    const int32_t v = static_cast<int32_t>((static_cast<uint32_t>(d[3 * i]) << 8) |
                                                           (static_cast<uint32_t>(d[3 * i + 1]) << 16) |
                                                           (static_cast<uint32_t>(d[3 * i + 2]) << 24)) >> 8;
                    (*pcm)[base + i] = static_cast<float>(v / 8388608.0);
                }
            } else if (outBits_ == 32) {
                pcm->resize(base + length / 4);
                const int32_t* s = reinterpret_cast<const int32_t*>(d);
                for (size_t i = 0; i < length / 4; i++) (*pcm)[base + i] = static_cast<float>(s[i] / 2147483648.0);
            }
            b->Unlock();
        }
    }

    // ---- Audio output (audioLock_ held) ----

    void openOutput() {
        closeOutput();
        lastOpenAttempt_ = GetTickCount64();
        ComPtr<IMMDeviceEnumerator> devices;
        ComPtr<IMMDevice> endpoint;
        HRESULT hr = CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, IID_PPV_ARGS(&devices));
        if (SUCCEEDED(hr)) hr = devices->GetDefaultAudioEndpoint(eRender, eConsole, &endpoint);
        if (SUCCEEDED(hr)) hr = endpoint->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, reinterpret_cast<void**>(client_.GetAddressOf()));
        if (FAILED(hr)) {
            RTRACE("renderer %lld: no audio output (%s)", static_cast<long long>(rid_), hrText(hr).c_str());
            client_.Reset();
            return;
        }
        const int ch = queue_.channels;
        WAVEFORMATEXTENSIBLE f = {};
        f.Format.wFormatTag = WAVE_FORMAT_EXTENSIBLE;
        f.Format.nChannels = static_cast<WORD>(ch);
        f.Format.nSamplesPerSec = rate_;
        f.Format.wBitsPerSample = 32;
        f.Format.nBlockAlign = static_cast<WORD>(4 * ch);
        f.Format.nAvgBytesPerSec = rate_ * f.Format.nBlockAlign;
        f.Format.cbSize = sizeof(WAVEFORMATEXTENSIBLE) - sizeof(WAVEFORMATEX);
        f.Samples.wValidBitsPerSample = 32;
        f.dwChannelMask = ch == 1   ? KSAUDIO_SPEAKER_MONO
                          : ch == 2 ? KSAUDIO_SPEAKER_STEREO
                          : ch == 4 ? KSAUDIO_SPEAKER_QUAD
                          : ch == 6 ? KSAUDIO_SPEAKER_5POINT1
                          : ch == 8 ? KSAUDIO_SPEAKER_7POINT1_SURROUND
                                    : 0;
        f.SubFormat = KSDATAFORMAT_SUBTYPE_IEEE_FLOAT;
        const REFERENCE_TIME buffer = 400'000;  // 40 ms
        hr = client_->Initialize(AUDCLNT_SHAREMODE_SHARED,
                                 AUDCLNT_STREAMFLAGS_EVENTCALLBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM |
                                     AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY,
                                 buffer, 0, &f.Format, nullptr);
        if (SUCCEEDED(hr)) hr = client_->SetEventHandle(audioEvent_);
        if (SUCCEEDED(hr)) hr = client_->GetBufferSize(&bufferFrames_);
        if (SUCCEEDED(hr)) hr = client_->GetService(IID_PPV_ARGS(&render_));
        if (SUCCEEDED(hr)) hr = client_->Start();
        if (FAILED(hr)) {
            RTRACE("renderer %lld: audio output refused %u Hz x%d (%s)", static_cast<long long>(rid_), rate_, ch,
                   hrText(hr).c_str());
            render_.Reset();
            client_.Reset();
            return;
        }
        resync_ = true;
    }

    void closeOutput() {
        if (client_) client_->Stop();
        render_.Reset();
        client_.Reset();
        bufferFrames_ = 0;
    }

    void dropOutputBuffer() {
        if (!client_) return;
        client_->Stop();
        client_->Reset();
        client_->Start();
    }

    double clockAt(LONGLONG qpc) const {
        return clockBaseUs_ + static_cast<double>(qpc - clockBaseQpc_) * 1e6 / static_cast<double>(qpcFrequency()) * clockRate_;
    }

    void audioLoop() {
        std::vector<float> scratch;
        while (!audioStop_) {
            WaitForSingleObject(audioEvent_, 20);
            if (audioStop_) break;
            std::lock_guard<std::mutex> l(audioLock_);
            if (!rate_ || !queue_.channels) continue;
            if (!client_) {
                // No device (none plugged, or it went away): retried now and then.
                if (GetTickCount64() - lastOpenAttempt_ > 1000) openOutput();
                if (!client_) continue;
            }
            UINT32 padding = 0;
            HRESULT hr = client_->GetCurrentPadding(&padding);
            if (hr == AUDCLNT_E_DEVICE_INVALIDATED) {
                openOutput();
                continue;
            }
            if (FAILED(hr) || padding >= bufferFrames_) continue;
            const UINT32 avail = bufferFrames_ - padding;
            BYTE* out = nullptr;
            if (FAILED(render_->GetBuffer(avail, &out))) continue;
            double rate, nowUs;
            {
                std::lock_guard<std::mutex> c(clockLock_);
                rate = clockRate_;
                nowUs = clockAt(qpcNow());
            }
            if (rate <= 0) {
                render_->ReleaseBuffer(avail, AUDCLNT_BUFFERFLAGS_SILENT);
                resync_ = true;
                continue;
            }
            float* pcm = reinterpret_cast<float*>(out);
            // The source frame that should play when this write reaches the speaker.
            const double expected = (nowUs + padding * 1e6 / rate_ * rate) * rate_ / 1e6;
            const bool pitch = preservesPitch_ && std::fabs(rate - 1.0) > 0.01;
            const double cursor = pitch ? wsola_.cursor(rate) : readPosition_;
            double r = rate;
            if (resync_ || pitch != stretching_ || std::fabs(cursor - expected) > rate_ * 0.04) {
                readPosition_ = std::floor(expected);
                wsola_.reset(std::floor(expected));
                stretching_ = pitch;
                resync_ = false;
            } else {
                // Drift between the device's clock and ours: made up by a slight speed change.
                const double error = expected - cursor;
                if (std::fabs(error) > rate_ * 0.002) r = rate * (1.0 + (std::max)(-0.01, (std::min)(0.01, error / (rate_ * 0.5))));
                else if (!pitch && rate == 1.0) readPosition_ = std::round(readPosition_);
            }
            const int ch = queue_.channels;
            if (pitch) {
                wsola_.produce(queue_, pcm, static_cast<int>(avail), r);
            } else if (r == 1.0 && readPosition_ == std::floor(readPosition_)) {
                queue_.read(static_cast<LONGLONG>(readPosition_), static_cast<int>(avail), pcm);
                readPosition_ += avail;
            } else {
                // Tape speed: linear interpolation between the source frames.
                scratch.resize(static_cast<size_t>(ch));
                for (UINT32 i = 0; i < avail; i++) {
                    const double p = readPosition_ + i * r;
                    const LONGLONG k = static_cast<LONGLONG>(std::floor(p));
                    const float frac = static_cast<float>(p - k);
                    for (int c = 0; c < ch; c++) {
                        const float a = queue_.at(k, c), b = queue_.at(k + 1, c);
                        pcm[static_cast<size_t>(i) * ch + c] = a + (b - a) * frac;
                    }
                }
                readPosition_ += avail * r;
            }
            const float v = volume_.load();
            if (v != 1.0f) {
                for (size_t i = 0; i < static_cast<size_t>(avail) * ch; i++) pcm[i] *= v;
            }
            render_->ReleaseBuffer(avail, 0);
            queue_.dropBefore(static_cast<LONGLONG>((pitch ? wsola_.cursor(rate) : readPosition_) - rate_));
        }
        nmDetach();
    }

    const bool withVideo_;
    std::atomic<bool> released_{false};
    std::shared_ptr<NmDevice> device_;
    ComPtr<ID3D11VideoDevice> videoDevice_;
    ComPtr<ID3D11VideoContext> videoContext_;

    // Video: videoLock_ guards the queue and the decoder's replacement; the decoding thread owns
    // the decoder and the conversion state while it runs.
    std::mutex videoLock_;
    std::condition_variable videoWake_, videoIdle_;
    std::deque<VideoInput> videoQueue_;
    bool videoBusy_ = false, videoStop_ = false;
    std::thread videoThread_;
    ComPtr<IMFTransform> mft_;
    bool d3dDecode_ = false;
    int codec_ = -1;
    std::vector<BYTE> header_;  // parameter sets with start codes; MPEG-2 / MPEG-4: the sequence header
    std::vector<BYTE> userData_;  // VC-1: MF_MT_USER_DATA
    std::deque<std::pair<LONGLONG, jlong>> pending_;  // samples in the decoder: time, token
    jlong lastToken_ = 0;
    bool discontinuity_ = false;
    GUID outSubtype_ = GUID_NULL;
    UINT codedWidth_ = 0, codedHeight_ = 0;
    LONG defaultStride_ = 0;
    RECT crop_ = {};
    bool bt709_ = true, fullRange_ = false;
    ComPtr<ID3D11VideoProcessorEnumerator> processorEnum_;
    ComPtr<ID3D11VideoProcessor> processor_;
    SIZE processorIn_ = {};
    ComPtr<ID3D11Texture2D> staging_, upload_;
    std::shared_ptr<FramePool> pool_;

    // Presentation.
    std::mutex presentLock_;
    ComPtr<ID3D11Texture2D> shared_;
    ComPtr<IDXGIKeyedMutex> keyed_;
    UINT sharedWidth_ = 0, sharedHeight_ = 0;

    // Clock.
    std::mutex clockLock_;
    double clockBaseUs_ = 0, clockRate_ = 0;
    LONGLONG clockBaseQpc_ = 0;

    // Audio: audioLock_ guards the decoder, the queue and the output.
    std::mutex audioLock_;
    ComPtr<IMFTransform> amft_;
    bool pcmInput_ = false, outFloat_ = true;
    int pcmCodec_ = 0, inChannels_ = 0, trimFrames_ = 0;
    UINT32 outBits_ = 32, rate_ = 0, outRate_ = 0, outChannels_ = 0;
    std::vector<BYTE> flacHeader_;
    bool flacHeaderPending_ = false;
    PcmQueue queue_;
    Wsola wsola_;
    ComPtr<AudioEffect> effect_;
    std::atomic<float> volume_{1.0f};
    std::atomic<bool> preservesPitch_{true};
    std::atomic<bool> audioStop_{false};
    HANDLE audioEvent_ = nullptr;
    std::thread audioThread_;
    ComPtr<IAudioClient> client_;
    ComPtr<IAudioRenderClient> render_;
    UINT32 bufferFrames_ = 0;
    ULONGLONG lastOpenAttempt_ = 0;
    bool resync_ = true, stretching_ = false;
    double readPosition_ = 0;
};

std::mutex g_registryLock;
std::map<jlong, std::shared_ptr<Renderer>> g_renderers;

std::shared_ptr<Renderer> find(jlong rid) {
    std::lock_guard<std::mutex> l(g_registryLock);
    auto it = g_renderers.find(rid);
    return it == g_renderers.end() ? nullptr : it->second;
}

std::vector<BYTE> bytesOf(JNIEnv* e, jbyteArray array) {
    if (!array) return {};
    const jsize n = e->GetArrayLength(array);
    std::vector<BYTE> out(static_cast<size_t>(n));
    if (n) e->GetByteArrayRegion(array, 0, n, reinterpret_cast<jbyte*>(out.data()));
    return out;
}

jstring refusal(JNIEnv* e, const std::string& message) { return message.empty() ? nullptr : e->NewStringUTF(message.c_str()); }

}  // namespace

bool nmSampleRendererOnLoad(JNIEnv* e) {
    jclass local = e->FindClass("dev/nucleusframework/mediaplayer/windows/WindowsSampleBridge");
    if (!local) {
        nucleus_jni_clear_exception(e);
        return false;
    }
    g_bridge = static_cast<jclass>(e->NewGlobalRef(local));
    e->DeleteLocalRef(local);
    g_onFrameDecoded = e->GetStaticMethodID(g_bridge, "onFrameDecoded", "(JJJJ)V");
    g_onDecodeFailed = e->GetStaticMethodID(g_bridge, "onDecodeFailed", "(JJLjava/lang/String;)V");
    g_onTexture = e->GetStaticMethodID(g_bridge, "onTexture", "(JJII)V");
    g_onFrame = e->GetStaticMethodID(g_bridge, "onFrame", "(J)V");
    if (!g_onFrameDecoded || !g_onDecodeFailed || !g_onTexture || !g_onFrame) {
        nucleus_jni_clear_exception(e);
        e->DeleteGlobalRef(g_bridge);
        g_bridge = nullptr;
        return false;
    }
    return true;
}

int nmSampleRendererLive() { return g_live.load(); }

// ---- JNI entry points ----------------------------------------------------------------------------

#define BRIDGE(name) Java_dev_nucleusframework_mediaplayer_windows_WindowsSampleBridge_##name

extern "C" {

JNIEXPORT jboolean JNICALL BRIDGE(nCreate)(JNIEnv*, jclass, jlong rid, jboolean video) {
    auto r = std::make_shared<Renderer>(rid, video == JNI_TRUE);
    std::lock_guard<std::mutex> l(g_registryLock);
    g_renderers[rid] = r;
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL BRIDGE(nConfigureVideo)(JNIEnv* e, jclass, jlong rid, jint codec, jint width, jint height,
                                                  jobjectArray sets, jbyteArray record) {
    auto r = find(rid);
    if (!r) return refusal(e, "released");
    std::vector<std::vector<BYTE>> list;
    const jsize n = sets ? e->GetArrayLength(sets) : 0;
    for (jsize i = 0; i < n; i++) {
        auto set = static_cast<jbyteArray>(e->GetObjectArrayElement(sets, i));
        list.push_back(bytesOf(e, set));
        e->DeleteLocalRef(set);
    }
    return refusal(e, r->configureVideo(codec, width, height, list, bytesOf(e, record)));
}

JNIEXPORT jstring JNICALL BRIDGE(nConfigureAudio)(JNIEnv* e, jclass, jlong rid, jint codec, jint rate, jint channels,
                                                  jbyteArray cookie, jint delay) {
    auto r = find(rid);
    if (!r) return refusal(e, "released");
    return refusal(e, r->configureAudio(codec, rate, channels, bytesOf(e, cookie), delay));
}

JNIEXPORT void JNICALL BRIDGE(nDecodeVideo)(JNIEnv* e, jclass, jlong rid, jbyteArray data, jlong ptsUs, jboolean key,
                                            jlong token) {
    if (auto r = find(rid)) r->decodeVideo(bytesOf(e, data), ptsUs, key == JNI_TRUE, token);
}

JNIEXPORT void JNICALL BRIDGE(nFlushVideo)(JNIEnv*, jclass, jlong rid) {
    if (auto r = find(rid)) r->flushVideo();
}

JNIEXPORT void JNICALL BRIDGE(nPresent)(JNIEnv* e, jclass, jlong rid, jlong frame) {
    Frame* f = reinterpret_cast<Frame*>(static_cast<intptr_t>(frame));
    auto r = find(rid);
    if (!r) {
        delete f;
        return;
    }
    r->present(f, e);
}

JNIEXPORT void JNICALL BRIDGE(nReleaseFrame)(JNIEnv*, jclass, jlong frame) {
    delete reinterpret_cast<Frame*>(static_cast<intptr_t>(frame));
}

JNIEXPORT void JNICALL BRIDGE(nQueueAudio)(JNIEnv* e, jclass, jlong rid, jbyteArray data, jlong ptsUs) {
    auto r = find(rid);
    if (!r) return;
    const std::vector<BYTE> bytes = bytesOf(e, data);
    if (!bytes.empty()) r->queueAudio(bytes.data(), bytes.size(), ptsUs);
}

JNIEXPORT void JNICALL BRIDGE(nFlushAudio)(JNIEnv*, jclass, jlong rid) {
    if (auto r = find(rid)) r->flushAudio();
}

JNIEXPORT void JNICALL BRIDGE(nSetClock)(JNIEnv*, jclass, jlong rid, jlong us, jfloat rate) {
    if (auto r = find(rid)) r->setClock(us, rate);
}

JNIEXPORT jlong JNICALL BRIDGE(nClock)(JNIEnv*, jclass, jlong rid) {
    auto r = find(rid);
    return r ? r->clockUs() : 0;
}

JNIEXPORT void JNICALL BRIDGE(nSetVolume)(JNIEnv*, jclass, jlong rid, jfloat volume) {
    if (auto r = find(rid)) r->setVolume(volume);
}

JNIEXPORT void JNICALL BRIDGE(nSetPreservesPitch)(JNIEnv*, jclass, jlong rid, jboolean preserves) {
    if (auto r = find(rid)) r->setPreservesPitch(preserves == JNI_TRUE);
}

JNIEXPORT void JNICALL BRIDGE(nSetAudioEffects)(JNIEnv* e, jclass, jlong rid, jfloat gainDb, jfloatArray hz,
                                                jfloatArray db) {
    auto r = find(rid);
    if (!r) return;
    const jsize n = (std::min)(e->GetArrayLength(hz), e->GetArrayLength(db));
    std::vector<jfloat> f(static_cast<size_t>(n)), g(static_cast<size_t>(n));
    if (n > 0) {
        e->GetFloatArrayRegion(hz, 0, n, f.data());
        e->GetFloatArrayRegion(db, 0, n, g.data());
    }
    std::vector<std::pair<float, float>> bands;
    for (jsize i = 0; i < n; i++) bands.emplace_back(f[static_cast<size_t>(i)], g[static_cast<size_t>(i)]);
    r->setEffects(gainDb, std::move(bands));
}

JNIEXPORT jintArray JNICALL BRIDGE(nCaptureFrame)(JNIEnv* e, jclass, jlong rid) {
    auto r = find(rid);
    std::vector<int32_t> pixels;
    UINT w = 0, h = 0;
    if (!r || !r->capture(&pixels, &w, &h)) return nullptr;
    jintArray out = e->NewIntArray(static_cast<jsize>(pixels.size() + 2));
    if (!out) return nullptr;
    const jint size[2] = {static_cast<jint>(w), static_cast<jint>(h)};
    e->SetIntArrayRegion(out, 0, 2, size);
    e->SetIntArrayRegion(out, 2, static_cast<jsize>(pixels.size()), reinterpret_cast<const jint*>(pixels.data()));
    return out;
}

JNIEXPORT jfloat JNICALL BRIDGE(nOutputLevel)(JNIEnv*, jclass, jlong rid) {
    auto r = find(rid);
    return r ? r->level() : NAN;
}

JNIEXPORT void JNICALL BRIDGE(nRelease)(JNIEnv*, jclass, jlong rid) {
    std::shared_ptr<Renderer> r;
    {
        std::lock_guard<std::mutex> l(g_registryLock);
        auto it = g_renderers.find(rid);
        if (it == g_renderers.end()) return;
        r = it->second;
        g_renderers.erase(it);
    }
    r->release();
}

}  // extern "C"
