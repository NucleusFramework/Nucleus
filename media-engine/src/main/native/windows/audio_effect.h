// The audio effect every Media Foundation engine of ours carries (IMFMediaEngineEx::InsertAudioEffect):
// a gain (MediaPlaybackState.loudnessGainDb), peaking filters (MediaPlaybackState.equalizer) and
// the RMS level of what comes out (the conformance runner's oracle). 32-bit float PCM in and out,
// processed in place; the topology loader converts around it. Flat and unity, it only measures.
#pragma once

#include <windows.h>
#include <mfapi.h>
#include <mferror.h>
#include <mftransform.h>
#include <wrl/client.h>

#include <atomic>
#include <cmath>
#include <mutex>
#include <utility>
#include <vector>

class AudioEffect final : public IMFTransform {
public:
    // Applied from the next buffer on: [gainDb], and one peaking filter per (Hz, dB) band.
    void setEffects(float gainDb, std::vector<std::pair<float, float>> bands) {
        std::lock_guard<std::mutex> l(lock_);
        gain_ = std::pow(10.0f, gainDb / 20.0f);
        bands_ = std::move(bands);
        rebuildFilters();
    }

    // The RMS level of the last buffer processed, in dBFS; NaN before any.
    float levelDb() const { return levelDb_.load(); }

    // Outside a topology (the demuxed sessions' renderer): the format of what processInPlace gets.
    void configure(UINT32 channels, UINT32 rate) {
        std::lock_guard<std::mutex> l(lock_);
        channels_ = channels;
        rate_ = rate;
        rebuildFilters();
    }

    // Interleaved float samples ([n] values, every channel), in place.
    void processInPlace(float* samples, size_t n) {
        std::lock_guard<std::mutex> l(lock_);
        process(samples, n);
    }

    // Forgets the filters' history (a seek).
    void reset() {
        std::lock_guard<std::mutex> l(lock_);
        resetState();
    }

    // IUnknown
    STDMETHODIMP QueryInterface(REFIID riid, void** out) override {
        if (!out) return E_POINTER;
        if (riid == __uuidof(IUnknown) || riid == __uuidof(IMFTransform)) {
            *out = static_cast<IMFTransform*>(this);
            AddRef();
            return S_OK;
        }
        *out = nullptr;
        return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return ++refs_; }
    STDMETHODIMP_(ULONG) Release() override {
        const ULONG n = --refs_;
        if (n == 0) delete this;
        return n;
    }

    // IMFTransform: one input, one output stream.
    STDMETHODIMP GetStreamLimits(DWORD* inMin, DWORD* inMax, DWORD* outMin, DWORD* outMax) override {
        *inMin = *inMax = *outMin = *outMax = 1;
        return S_OK;
    }
    STDMETHODIMP GetStreamCount(DWORD* in, DWORD* out) override {
        *in = *out = 1;
        return S_OK;
    }
    STDMETHODIMP GetStreamIDs(DWORD, DWORD*, DWORD, DWORD*) override { return E_NOTIMPL; }
    STDMETHODIMP GetInputStreamInfo(DWORD id, MFT_INPUT_STREAM_INFO* info) override {
        if (id != 0) return MF_E_INVALIDSTREAMNUMBER;
        *info = {};
        return S_OK;
    }
    STDMETHODIMP GetOutputStreamInfo(DWORD id, MFT_OUTPUT_STREAM_INFO* info) override {
        if (id != 0) return MF_E_INVALIDSTREAMNUMBER;
        *info = {};
        // The input sample, processed in place, is the output.
        info->dwFlags = MFT_OUTPUT_STREAM_PROVIDES_SAMPLES | MFT_OUTPUT_STREAM_WHOLE_SAMPLES;
        return S_OK;
    }
    STDMETHODIMP GetAttributes(IMFAttributes**) override { return E_NOTIMPL; }
    STDMETHODIMP GetInputStreamAttributes(DWORD, IMFAttributes**) override { return E_NOTIMPL; }
    STDMETHODIMP GetOutputStreamAttributes(DWORD, IMFAttributes**) override { return E_NOTIMPL; }
    STDMETHODIMP DeleteInputStream(DWORD) override { return E_NOTIMPL; }
    STDMETHODIMP AddInputStreams(DWORD, DWORD*) override { return E_NOTIMPL; }

    STDMETHODIMP GetInputAvailableType(DWORD id, DWORD index, IMFMediaType** type) override {
        if (id != 0) return MF_E_INVALIDSTREAMNUMBER;
        if (index > 0) return MF_E_NO_MORE_TYPES;
        std::lock_guard<std::mutex> l(lock_);
        return availableType(out_, type);
    }
    STDMETHODIMP GetOutputAvailableType(DWORD id, DWORD index, IMFMediaType** type) override {
        if (id != 0) return MF_E_INVALIDSTREAMNUMBER;
        if (index > 0) return MF_E_NO_MORE_TYPES;
        std::lock_guard<std::mutex> l(lock_);
        return availableType(in_, type);
    }
    STDMETHODIMP SetInputType(DWORD id, IMFMediaType* type, DWORD flags) override {
        if (id != 0) return MF_E_INVALIDSTREAMNUMBER;
        std::lock_guard<std::mutex> l(lock_);
        if (pending_) return MF_E_TRANSFORM_CANNOT_CHANGE_MEDIATYPE_WHILE_PROCESSING;
        if (type && (!isFloatAudio(type) || (out_ && !sameFormat(type, out_.Get())))) return MF_E_INVALIDMEDIATYPE;
        if (flags & MFT_SET_TYPE_TEST_ONLY) return S_OK;
        in_ = type;
        if (type) {
            channels_ = MFGetAttributeUINT32(type, MF_MT_AUDIO_NUM_CHANNELS, 0);
            rate_ = MFGetAttributeUINT32(type, MF_MT_AUDIO_SAMPLES_PER_SECOND, 0);
            rebuildFilters();
        }
        return S_OK;
    }
    STDMETHODIMP SetOutputType(DWORD id, IMFMediaType* type, DWORD flags) override {
        if (id != 0) return MF_E_INVALIDSTREAMNUMBER;
        std::lock_guard<std::mutex> l(lock_);
        if (pending_) return MF_E_TRANSFORM_CANNOT_CHANGE_MEDIATYPE_WHILE_PROCESSING;
        if (type && (!isFloatAudio(type) || (in_ && !sameFormat(type, in_.Get())))) return MF_E_INVALIDMEDIATYPE;
        if (flags & MFT_SET_TYPE_TEST_ONLY) return S_OK;
        out_ = type;
        return S_OK;
    }
    STDMETHODIMP GetInputCurrentType(DWORD id, IMFMediaType** type) override {
        if (id != 0) return MF_E_INVALIDSTREAMNUMBER;
        std::lock_guard<std::mutex> l(lock_);
        if (!in_) return MF_E_TRANSFORM_TYPE_NOT_SET;
        *type = in_.Get();
        (*type)->AddRef();
        return S_OK;
    }
    STDMETHODIMP GetOutputCurrentType(DWORD id, IMFMediaType** type) override {
        if (id != 0) return MF_E_INVALIDSTREAMNUMBER;
        std::lock_guard<std::mutex> l(lock_);
        if (!out_) return MF_E_TRANSFORM_TYPE_NOT_SET;
        *type = out_.Get();
        (*type)->AddRef();
        return S_OK;
    }
    STDMETHODIMP GetInputStatus(DWORD id, DWORD* flags) override {
        if (id != 0) return MF_E_INVALIDSTREAMNUMBER;
        std::lock_guard<std::mutex> l(lock_);
        *flags = pending_ ? 0 : MFT_INPUT_STATUS_ACCEPT_DATA;
        return S_OK;
    }
    STDMETHODIMP GetOutputStatus(DWORD* flags) override {
        std::lock_guard<std::mutex> l(lock_);
        *flags = pending_ ? MFT_OUTPUT_STATUS_SAMPLE_READY : 0;
        return S_OK;
    }
    STDMETHODIMP SetOutputBounds(LONGLONG, LONGLONG) override { return E_NOTIMPL; }
    STDMETHODIMP ProcessEvent(DWORD, IMFMediaEvent*) override { return E_NOTIMPL; }
    STDMETHODIMP ProcessMessage(MFT_MESSAGE_TYPE message, ULONG_PTR) override {
        std::lock_guard<std::mutex> l(lock_);
        if (message == MFT_MESSAGE_COMMAND_FLUSH) {
            pending_.Reset();
            resetState();
        }
        return S_OK;
    }
    STDMETHODIMP ProcessInput(DWORD id, IMFSample* sample, DWORD) override {
        if (id != 0) return MF_E_INVALIDSTREAMNUMBER;
        if (!sample) return E_POINTER;
        std::lock_guard<std::mutex> l(lock_);
        if (!in_ || !out_) return MF_E_NOTACCEPTING;
        if (pending_) return MF_E_NOTACCEPTING;
        pending_ = sample;
        return S_OK;
    }
    STDMETHODIMP ProcessOutput(DWORD, DWORD count, MFT_OUTPUT_DATA_BUFFER* buffers, DWORD* status) override {
        if (count != 1 || !buffers) return E_INVALIDARG;
        std::lock_guard<std::mutex> l(lock_);
        *status = 0;
        if (!pending_) return MF_E_TRANSFORM_NEED_MORE_INPUT;
        Microsoft::WRL::ComPtr<IMFMediaBuffer> buffer;
        if (SUCCEEDED(pending_->ConvertToContiguousBuffer(&buffer))) {
            BYTE* data = nullptr;
            DWORD length = 0;
            if (SUCCEEDED(buffer->Lock(&data, nullptr, &length))) {
                process(reinterpret_cast<float*>(data), length / sizeof(float));
                buffer->Unlock();
            }
        }
        buffers[0].pSample = pending_.Detach();  // the caller owns the reference now
        buffers[0].dwStatus = 0;
        return S_OK;
    }

private:
    struct Biquad {
        double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0;
        std::vector<double> z1, z2;  // per channel, transposed direct form II
    };

    static bool isFloatAudio(IMFMediaType* t) {
        GUID major = GUID_NULL, sub = GUID_NULL;
        return SUCCEEDED(t->GetGUID(MF_MT_MAJOR_TYPE, &major)) && major == MFMediaType_Audio &&
               SUCCEEDED(t->GetGUID(MF_MT_SUBTYPE, &sub)) && sub == MFAudioFormat_Float &&
               MFGetAttributeUINT32(t, MF_MT_AUDIO_BITS_PER_SAMPLE, 32) == 32;
    }
    static bool sameFormat(IMFMediaType* a, IMFMediaType* b) {
        return MFGetAttributeUINT32(a, MF_MT_AUDIO_NUM_CHANNELS, 0) == MFGetAttributeUINT32(b, MF_MT_AUDIO_NUM_CHANNELS, 0) &&
               MFGetAttributeUINT32(a, MF_MT_AUDIO_SAMPLES_PER_SECOND, 0) ==
                   MFGetAttributeUINT32(b, MF_MT_AUDIO_SAMPLES_PER_SECOND, 0);
    }
    // The other side's type when set (out = in), else a partial float PCM type.
    static HRESULT availableType(const Microsoft::WRL::ComPtr<IMFMediaType>& other, IMFMediaType** type) {
        if (other) {
            *type = other.Get();
            (*type)->AddRef();
            return S_OK;
        }
        Microsoft::WRL::ComPtr<IMFMediaType> t;
        HRESULT hr = MFCreateMediaType(&t);
        if (SUCCEEDED(hr)) hr = t->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Audio);
        if (SUCCEEDED(hr)) hr = t->SetGUID(MF_MT_SUBTYPE, MFAudioFormat_Float);
        if (SUCCEEDED(hr)) *type = t.Detach();
        return hr;
    }

    // RBJ peaking filters at the bands asked for; none when flat or the rate is unknown.
    void rebuildFilters() {
        filters_.clear();
        if (!rate_ || !channels_) return;
        for (const auto& [hz, db] : bands_) {
            if (db == 0.0f || hz <= 0.0f || hz >= rate_ / 2.0f) continue;
            const double a = std::pow(10.0, db / 40.0);
            const double w0 = 2.0 * 3.14159265358979 * hz / rate_;
            const double alpha = std::sin(w0) / (2.0 * 1.41);
            const double a0 = 1.0 + alpha / a;
            Biquad f;
            f.b0 = (1.0 + alpha * a) / a0;
            f.b1 = (-2.0 * std::cos(w0)) / a0;
            f.b2 = (1.0 - alpha * a) / a0;
            f.a1 = (-2.0 * std::cos(w0)) / a0;
            f.a2 = (1.0 - alpha / a) / a0;
            f.z1.assign(channels_, 0.0);
            f.z2.assign(channels_, 0.0);
            filters_.push_back(std::move(f));
        }
    }
    void resetState() {
        for (auto& f : filters_) {
            std::fill(f.z1.begin(), f.z1.end(), 0.0);
            std::fill(f.z2.begin(), f.z2.end(), 0.0);
        }
    }

    // Interleaved samples, in place: filters, gain, then the level of the result.
    void process(float* s, size_t n) {
        if (!channels_ || !n) return;
        double sum = 0;
        for (size_t i = 0; i < n; i++) {
            const size_t c = i % channels_;
            double x = s[i];
            for (auto& f : filters_) {
                const double y = f.b0 * x + f.z1[c];
                f.z1[c] = f.b1 * x - f.a1 * y + f.z2[c];
                f.z2[c] = f.b2 * x - f.a2 * y;
                x = y;
            }
            x *= gain_;
            s[i] = static_cast<float>(x);
            sum += x * x;
        }
        const double rms = std::sqrt(sum / n);
        levelDb_ = rms > 0 ? static_cast<float>((std::max)(-100.0, 20.0 * std::log10(rms))) : -100.0f;
    }

    std::atomic<ULONG> refs_{1};
    std::mutex lock_;
    Microsoft::WRL::ComPtr<IMFMediaType> in_, out_;
    Microsoft::WRL::ComPtr<IMFSample> pending_;
    UINT32 channels_ = 0, rate_ = 0;
    float gain_ = 1.0f;
    std::vector<std::pair<float, float>> bands_;
    std::vector<Biquad> filters_;
    std::atomic<float> levelDb_{NAN};
};
