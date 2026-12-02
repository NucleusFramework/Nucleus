// Generates the media-player conformance fixtures with Media Foundation's SinkWriter
// (H.264 + AAC in MP4, AAC in M4A, MP3, FLAC) and a hand-written WAV. Run once on Windows; the
// outputs are committed in media-player/fixtures/ and shared by every platform's conformance
// runner. `gen_fixtures <dir> audio` only writes the audio-format fixtures.
//
// Each video is a sequence of solid-colour segments (one colour per second, see SEGMENTS),
// so a runner can tell which second is on screen from one pixel. Audio is a sine tone.
//
// Build: build.bat next to this file.

#include <windows.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mfreadwrite.h>
#include <mferror.h>
#include <algorithm>
#include <functional>
#include <cstring>
#include <map>
#include <cmath>
#include <cstdio>
#include <cstdint>
#include <vector>
#include <string>
#include <climits>

#pragma comment(lib, "mfplat.lib")
#pragma comment(lib, "mfreadwrite.lib")
#pragma comment(lib, "mf.lib")
#pragma comment(lib, "mfuuid.lib")
#pragma comment(lib, "ole32.lib")

#define CHECK(x)                                                                   \
    do {                                                                           \
        HRESULT hr__ = (x);                                                        \
        if (FAILED(hr__)) {                                                        \
            fprintf(stderr, "%s failed: 0x%08lx (line %d)\n", #x, hr__, __LINE__); \
            exit(1);                                                               \
        }                                                                          \
    } while (0)

template <class T> struct Com {
    T* p = nullptr;
    ~Com() { if (p) p->Release(); }
    T** operator&() { return &p; }
    T* operator->() { return p; }
    operator T*() { return p; }
};

// Segment colours, one per second, cycling: red, green, blue, yellow, magenta, cyan.
static const uint32_t SEGMENTS[] = {0xFF0000, 0x00FF00, 0x0000FF, 0xFFFF00, 0xFF00FF, 0x00FFFF};
static const int SEGMENT_COUNT = 6;

static const UINT32 FPS = 30;

// The frame number, in the bottom quarter of every frame: FRAME_BITS blocks side by side, white
// for 1 and black for 0, least significant bit first, then one odd-parity block. Blocks are
// large and flat, so a runner reads each one from the pixel at its centre whatever the scaling
// and the codec did to the edges.
static const int FRAME_BITS = 11; // up to 2047 frames: 68 s at 30 fps
static const int FRAME_BLOCKS = FRAME_BITS + 1;

static void paintFrame(uint32_t* px, int w, int h, uint32_t rgb, int frame) {
    const int bandTop = h * 3 / 4;
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            uint32_t c = rgb;
            if (y >= bandTop) {
                const int block = x * FRAME_BLOCKS / w;
                int bit;
                if (block < FRAME_BITS) {
                    bit = (frame >> block) & 1;
                } else {
                    // Odd parity: an all-black band (no picture) never reads as frame 0.
                    bit = 1;
                    for (int b = 0; b < FRAME_BITS; b++) bit ^= (frame >> b) & 1;
                }
                c = bit ? 0xFFFFFF : 0x000000;
            }
            px[y * w + x] = 0xFF000000u | c; // X8R8G8B8, top-down
        }
    }
}
static const UINT32 SAMPLE_RATE = 48000;
static const UINT32 CHANNELS = 2;

struct Spec {
    std::wstring path;
    int width, height;    // 0 = no video
    int seconds;
    bool audio;
    int colourOffset;     // first segment colour
    int rotation = 0;     // display rotation written in the track (MF_MT_VIDEO_ROTATION), degrees
    bool wmv = false;     // ASF / WMV3 instead of MP4 / H.264
    GUID audioFormat = MFAudioFormat_AAC; // or MFAudioFormat_MP3 (audio only)
    bool fragmented = false; // fragmented MP4 (re-muxed into an HLS segment)
    int firstSecond = 0;
    double toneHz = 440.0;   // the tone's pitch (an alternate audio track has its own)     // the fixture second this file starts at: frame numbers, colours and tone go on from there
};

// HLS: segments of 2 s, each starting on a key frame.
static const int HLS_SEGMENT_SECONDS = 2;

// CODECAPI_AVEncVideoForceKeyFrame, declared here rather than through initguid.h.


// The tone every fixture carries: 440 Hz at a quarter of full scale, the same on every channel.
static int16_t toneSample(long long index, double hz = 440.0) {
    double t = (double)index / SAMPLE_RATE;
    return (int16_t)(8192.0 * sin(2.0 * 3.14159265358979 * hz * t));
}

// The encoder's own output type for SAMPLE_RATE / CHANNELS, at the highest bitrate it offers.
static IMFMediaType* pickAudioType(const GUID& format) {
    Com<IMFCollection> types;
    CHECK(MFTranscodeGetAudioOutputAvailableTypes(format, MFT_ENUM_FLAG_ALL, nullptr, &types));
    DWORD count = 0;
    CHECK(types->GetElementCount(&count));
    IMFMediaType* best = nullptr;
    UINT32 bestRate = 0;
    for (DWORD i = 0; i < count; i++) {
        Com<IUnknown> unk;
        CHECK(types->GetElement(i, &unk));
        IMFMediaType* t = nullptr;
        CHECK(unk->QueryInterface(IID_PPV_ARGS(&t)));
        UINT32 rate = 0, channels = 0, bytes = 0;
        t->GetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, &rate);
        t->GetUINT32(MF_MT_AUDIO_NUM_CHANNELS, &channels);
        t->GetUINT32(MF_MT_AUDIO_AVG_BYTES_PER_SECOND, &bytes);
        if (rate == SAMPLE_RATE && channels == CHANNELS && (best == nullptr || bytes > bestRate)) {
            if (best) best->Release();
            best = t;
            bestRate = bytes;
        } else {
            t->Release();
        }
    }
    if (!best) {
        fprintf(stderr, "no %u Hz / %u ch output type\n", SAMPLE_RATE, CHANNELS);
        exit(1);
    }
    return best;
}

static void writeFile(const Spec& s) {
    Com<IMFSinkWriter> writer;
    Com<IMFAttributes> attrs;
    CHECK(MFCreateAttributes(&attrs, 2));
    CHECK(attrs->SetUINT32(MF_READWRITE_ENABLE_HARDWARE_TRANSFORMS, FALSE));
    if (s.fragmented) CHECK(attrs->SetGUID(MF_TRANSCODE_CONTAINERTYPE, MFTranscodeContainerType_FMPEG4));
    DeleteFileW(s.path.c_str());
    CHECK(MFCreateSinkWriterFromURL(s.path.c_str(), nullptr, attrs, &writer));

    DWORD videoStream = 0, audioStream = 0;
    bool video = s.width > 0;
    if (video) {
        Com<IMFMediaType> out;
        CHECK(MFCreateMediaType(&out));
        CHECK(out->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video));
        CHECK(out->SetGUID(MF_MT_SUBTYPE, s.wmv ? MFVideoFormat_WMV3 : MFVideoFormat_H264));
        CHECK(out->SetUINT32(MF_MT_AVG_BITRATE, 800000));
        CHECK(out->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive));
        if (!s.wmv) CHECK(out->SetUINT32(MF_MT_MPEG2_PROFILE, 66 /* baseline */));
        if (s.rotation) CHECK(out->SetUINT32(MF_MT_VIDEO_ROTATION, s.rotation));
        CHECK(MFSetAttributeSize(out, MF_MT_FRAME_SIZE, s.width, s.height));
        CHECK(MFSetAttributeRatio(out, MF_MT_FRAME_RATE, FPS, 1));
        CHECK(MFSetAttributeRatio(out, MF_MT_PIXEL_ASPECT_RATIO, 1, 1));
        CHECK(writer->AddStream(out, &videoStream));

        Com<IMFMediaType> in;
        CHECK(MFCreateMediaType(&in));
        CHECK(in->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video));
        CHECK(in->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_RGB32));
        CHECK(in->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive));
        CHECK(MFSetAttributeSize(in, MF_MT_FRAME_SIZE, s.width, s.height));
        CHECK(MFSetAttributeRatio(in, MF_MT_FRAME_RATE, FPS, 1));
        CHECK(MFSetAttributeRatio(in, MF_MT_PIXEL_ASPECT_RATIO, 1, 1));
        CHECK(in->SetUINT32(MF_MT_DEFAULT_STRIDE, s.width * 4));
        CHECK(writer->SetInputMediaType(videoStream, in, nullptr));
    }
    if (s.audio) {
        Com<IMFMediaType> out;
        if (s.audioFormat == MFAudioFormat_AAC) {
            CHECK(MFCreateMediaType(&out));
            CHECK(out->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Audio));
            CHECK(out->SetGUID(MF_MT_SUBTYPE, s.audioFormat));
            CHECK(out->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, 16));
            CHECK(out->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, SAMPLE_RATE));
            CHECK(out->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS, CHANNELS));
            CHECK(out->SetUINT32(MF_MT_AUDIO_AVG_BYTES_PER_SECOND, 16000));
        } else {
            // The MP3 and FLAC encoders only take one of the output types they enumerate.
            out.p = pickAudioType(s.audioFormat);
        }
        CHECK(writer->AddStream(out, &audioStream));

        Com<IMFMediaType> in;
        CHECK(MFCreateMediaType(&in));
        CHECK(in->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Audio));
        CHECK(in->SetGUID(MF_MT_SUBTYPE, MFAudioFormat_PCM));
        CHECK(in->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, 16));
        CHECK(in->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, SAMPLE_RATE));
        CHECK(in->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS, CHANNELS));
        CHECK(in->SetUINT32(MF_MT_AUDIO_BLOCK_ALIGNMENT, CHANNELS * 2));
        CHECK(in->SetUINT32(MF_MT_AUDIO_AVG_BYTES_PER_SECOND, SAMPLE_RATE * CHANNELS * 2));
        CHECK(writer->SetInputMediaType(audioStream, in, nullptr));
    }
    CHECK(writer->BeginWriting());

    // Video frames and 100 ms audio chunks are written interleaved by time: the MP4 sink
    // stalls a stream that runs too far ahead of the other.
    const LONGLONG frameDuration = 10'000'000LL / FPS;
    const int frames = video ? s.seconds * (int)FPS : 0;
    const UINT32 chunk = SAMPLE_RATE / 10;
    const int chunks = s.audio ? s.seconds * 10 : 0;
    int f = 0, c = 0;
    while (f < frames || c < chunks) {
        LONGLONG videoTime = f < frames ? f * frameDuration : LLONG_MAX;
        LONGLONG audioTime = c < chunks ? c * 1'000'000LL : LLONG_MAX;
        if (videoTime <= audioTime) {
            const DWORD bytes = s.width * s.height * 4;
            const int frame = f + s.firstSecond * (int)FPS;
            uint32_t rgb = SEGMENTS[(s.colourOffset + frame / (int)FPS) % SEGMENT_COUNT];
            Com<IMFMediaBuffer> buf;
            CHECK(MFCreateMemoryBuffer(bytes, &buf));
            BYTE* data = nullptr;
            CHECK(buf->Lock(&data, nullptr, nullptr));
            uint32_t* px = reinterpret_cast<uint32_t*>(data);
            paintFrame(px, s.width, s.height, rgb, frame);
            CHECK(buf->Unlock());
            CHECK(buf->SetCurrentLength(bytes));
            Com<IMFSample> sample;
            CHECK(MFCreateSample(&sample));
            CHECK(sample->AddBuffer(buf));
            CHECK(sample->SetSampleTime(videoTime));
            CHECK(sample->SetSampleDuration(frameDuration));
            CHECK(writer->WriteSample(videoStream, sample));
            f++;
        } else {
            // A 440 Hz tone at a quarter of full scale.
            const DWORD bytes = chunk * CHANNELS * 2;
            Com<IMFMediaBuffer> buf;
            CHECK(MFCreateMemoryBuffer(bytes, &buf));
            BYTE* data = nullptr;
            CHECK(buf->Lock(&data, nullptr, nullptr));
            int16_t* pcm = reinterpret_cast<int16_t*>(data);
            for (UINT32 i = 0; i < chunk; i++) {
                int16_t v = toneSample(((long long)s.firstSecond * 10 + c) * chunk + i, s.toneHz);
                for (UINT32 ch = 0; ch < CHANNELS; ch++) pcm[i * CHANNELS + ch] = v;
            }
            CHECK(buf->Unlock());
            CHECK(buf->SetCurrentLength(bytes));
            Com<IMFSample> sample;
            CHECK(MFCreateSample(&sample));
            CHECK(sample->AddBuffer(buf));
            CHECK(sample->SetSampleTime(audioTime));
            CHECK(sample->SetSampleDuration(1'000'000LL));
            CHECK(writer->WriteSample(audioStream, sample));
            c++;
        }
    }
    CHECK(writer->Finalize());
    wprintf(L"wrote %ls\n", s.path.c_str());
}

static void writeBytes(const std::wstring& path, const std::vector<BYTE>& bytes) {
    HANDLE h = CreateFileW(path.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, 0, nullptr);
    DWORD written = 0;
    WriteFile(h, bytes.data(), (DWORD)bytes.size(), &written, nullptr);
    CloseHandle(h);
    wprintf(L"wrote %ls\n", path.c_str());
}

// A canonical 16-bit PCM RIFF/WAVE file, written by hand: no encoder, no container quirks.
// The tone for [seconds], silent from second [silenceFrom] to [silenceTo] when given.
static void writeWav(const std::wstring& path, int seconds, int silenceFrom = -1, int silenceTo = -1) {
    const UINT32 frames = SAMPLE_RATE * seconds;
    const UINT32 dataBytes = frames * CHANNELS * 2;
    std::vector<BYTE> out;
    auto u32 = [&](UINT32 v) { for (int i = 0; i < 4; i++) out.push_back((BYTE)(v >> (8 * i))); };
    auto u16 = [&](UINT16 v) { out.push_back((BYTE)v); out.push_back((BYTE)(v >> 8)); };
    auto tag = [&](const char* t) { out.insert(out.end(), t, t + 4); };
    tag("RIFF"); u32(36 + dataBytes); tag("WAVE");
    tag("fmt "); u32(16); u16(1 /* PCM */); u16(CHANNELS); u32(SAMPLE_RATE);
    u32(SAMPLE_RATE * CHANNELS * 2); u16(CHANNELS * 2); u16(16);
    tag("data"); u32(dataBytes);
    for (UINT32 i = 0; i < frames; i++) {
        const bool silent = silenceFrom >= 0 && i >= (UINT32)silenceFrom * SAMPLE_RATE && i < (UINT32)silenceTo * SAMPLE_RATE;
        int16_t v = silent ? 0 : toneSample(i);
        for (UINT32 ch = 0; ch < CHANNELS; ch++) u16((UINT16)v);
    }
    writeBytes(path, out);
}

static uint8_t crc8(const std::vector<BYTE>& d, size_t from) {
    uint8_t c = 0;
    for (size_t i = from; i < d.size(); i++) {
        c ^= d[i];
        for (int b = 0; b < 8; b++) c = (uint8_t)((c & 0x80) ? (c << 1) ^ 0x07 : c << 1);
    }
    return c;
}

static uint16_t crc16(const std::vector<BYTE>& d, size_t from) {
    uint16_t c = 0;
    for (size_t i = from; i < d.size(); i++) {
        c ^= (uint16_t)(d[i] << 8);
        for (int b = 0; b < 8; b++) c = (uint16_t)((c & 0x8000) ? (c << 1) ^ 0x8005 : c << 1);
    }
    return c;
}

// A FLAC stream written by hand with VERBATIM subframes: valid, lossless and deterministic,
// where Media Foundation's FLAC encoder refuses every PCM input type.
static void writeFlac(const std::wstring& path, int seconds) {
    const UINT32 BLOCK = 4096;
    const UINT32 total = SAMPLE_RATE * seconds;
    std::vector<BYTE> out = {'f', 'L', 'a', 'C'};
    // STREAMINFO, the last metadata block: 34 bytes.
    out.insert(out.end(), {0x80, 0x00, 0x00, 34});
    auto be = [&](uint64_t v, int bytes) { for (int i = bytes - 1; i >= 0; i--) out.push_back((BYTE)(v >> (8 * i))); };
    be(BLOCK, 2);
    be(BLOCK, 2);
    be(0, 3); // min frame size: unknown
    be(0, 3); // max frame size: unknown
    // 20 bits sample rate, 3 bits channels - 1, 5 bits bits-per-sample - 1, 36 bits total samples.
    uint64_t packed = ((uint64_t)SAMPLE_RATE << 44) | ((uint64_t)(CHANNELS - 1) << 41) | ((uint64_t)15 << 36) | total;
    be(packed, 8);
    for (int i = 0; i < 16; i++) out.push_back(0); // MD5: unknown
    UINT32 frame = 0;
    for (UINT32 start = 0; start < total; start += BLOCK, frame++) {
        const UINT32 n = total - start < BLOCK ? total - start : BLOCK;
        const size_t frameStart = out.size();
        out.push_back(0xFF);
        out.push_back(0xF8); // sync, fixed block size
        // Block size: 4096 (code 12) or 16-bit (n - 1) after the header (code 7); 48 kHz (code 10).
        out.push_back((BYTE)(((n == BLOCK ? 12 : 7) << 4) | 10));
        out.push_back((BYTE)(((CHANNELS - 1) << 4) | (4 << 1))); // independent channels, 16 bits
        // Frame number, UTF-8 coded (< 0x800 here).
        if (frame < 0x80) {
            out.push_back((BYTE)frame);
        } else {
            out.push_back((BYTE)(0xC0 | (frame >> 6)));
            out.push_back((BYTE)(0x80 | (frame & 0x3F)));
        }
        if (n != BLOCK) be(n - 1, 2);
        out.push_back(crc8(out, frameStart));
        for (UINT32 ch = 0; ch < CHANNELS; ch++) {
            out.push_back(0x02); // VERBATIM subframe, no wasted bits
            for (UINT32 i = 0; i < n; i++) be((uint16_t)toneSample(start + i), 2);
        }
        be(crc16(out, frameStart), 2);
    }
    writeBytes(path, out);
}

// The audio formats every platform must play: one 4 s tone per format (AAC is audio-only-3s.m4a).
static void writeAudioFormats(const std::wstring& dir) {
    writeFile({dir + L"\\tone-4s.mp3", 0, 0, 4, true, 0, 0, false, MFAudioFormat_MP3});
    writeFlac(dir + L"\\tone-4s.flac", 4);
    writeWav(dir + L"\\tone-4s.wav", 4);
    // One second of tone, six of silence, one of tone: what skipping silences skips.
    writeWav(dir + L"\\silence-gap-8s.wav", 8, 1, 7);
}

// ---- HLS: a fragmented MP4 cut into an init segment, media segments and playlists ----

static uint32_t rd32(const std::vector<BYTE>& d, size_t at) {
    return (uint32_t)d[at] << 24 | (uint32_t)d[at + 1] << 16 | (uint32_t)d[at + 2] << 8 | d[at + 3];
}

static uint64_t rd64(const std::vector<BYTE>& d, size_t at) { return (uint64_t)rd32(d, at) << 32 | rd32(d, at + 4); }

struct Box {
    size_t start, size, body; // body: the first byte after the header
    std::string type;
};

// The boxes directly inside [from, to).
static std::vector<Box> boxes(const std::vector<BYTE>& d, size_t from, size_t to) {
    std::vector<Box> out;
    for (size_t at = from; at + 8 <= to;) {
        uint64_t size = rd32(d, at);
        size_t header = 8;
        if (size == 1) {
            size = rd64(d, at + 8);
            header = 16;
        } else if (size == 0) {
            size = to - at;
        }
        out.push_back({at, (size_t)size, at + header, std::string((const char*)&d[at + 4], 4)});
        at += (size_t)size;
    }
    return out;
}

static const Box* child(const std::vector<Box>& in, const char* type) {
    for (const auto& b : in)
        if (b.type == type) return &b;
    return nullptr;
}

static std::vector<BYTE> readFile(const std::wstring& path) {
    HANDLE h = CreateFileW(path.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING, 0, nullptr);
    if (h == INVALID_HANDLE_VALUE) {
        fwprintf(stderr, L"cannot read %ls\n", path.c_str());
        exit(1);
    }
    LARGE_INTEGER size;
    GetFileSizeEx(h, &size);
    std::vector<BYTE> d((size_t)size.QuadPart);
    DWORD read = 0;
    ReadFile(h, d.data(), (DWORD)d.size(), &read, nullptr);
    CloseHandle(h);
    return d;
}

static void writeText(const std::wstring& path, const std::string& text) {
    writeBytes(path, std::vector<BYTE>(text.begin(), text.end()));
}

static void fail(const char* why) {
    fprintf(stderr, "%s\n", why);
    exit(1);
}

struct Sample {
    uint64_t decode; // decode time, in the track's timescale
    uint32_t duration, size, flags;
    int32_t cto;
    size_t pos; // in the source file
};

struct Track {
    uint32_t id = 0, scale = 0;
    bool video = false;
    std::vector<Sample> samples;
};

static void put32(std::vector<BYTE>& o, uint32_t v) {
    for (int i = 3; i >= 0; i--) o.push_back((BYTE)(v >> (8 * i)));
}

static void put64(std::vector<BYTE>& o, uint64_t v) {
    put32(o, (uint32_t)(v >> 32));
    put32(o, (uint32_t)v);
}

static void putBox(std::vector<BYTE>& o, const char* type, const std::vector<BYTE>& body) {
    put32(o, (uint32_t)(8 + body.size()));
    o.insert(o.end(), type, type + 4);
    o.insert(o.end(), body.begin(), body.end());
}

// Every sample of a fragmented MP4 written by Media Foundation (fragments of a third of a second,
// absolute data offsets, no `tfdt`), by track, with decode times from 0.
static std::map<uint32_t, Track> readSamples(const std::vector<BYTE>& d) {
    const auto top = boxes(d, 0, d.size());
    const Box* moov = child(top, "moov");
    if (!moov) fail("no moov");
    std::map<uint32_t, Track> tracks;
    for (const auto& trak : boxes(d, moov->body, moov->start + moov->size)) {
        if (trak.type != "trak") continue;
        auto tb = boxes(d, trak.body, trak.start + trak.size);
        const Box* tkhd = child(tb, "tkhd");
        const Box* mdia = child(tb, "mdia");
        if (!tkhd || !mdia) continue;
        Track t;
        t.id = rd32(d, tkhd->body + (d[tkhd->body] == 1 ? 20 : 12));
        auto mb = boxes(d, mdia->body, mdia->start + mdia->size);
        const Box* mdhd = child(mb, "mdhd");
        const Box* hdlr = child(mb, "hdlr");
        if (!mdhd || !hdlr) continue;
        t.scale = rd32(d, mdhd->body + (d[mdhd->body] == 1 ? 20 : 12));
        t.video = std::string((const char*)&d[hdlr->body + 8], 4) == "vide";
        tracks[t.id] = t;
    }
    for (const auto& b : top) {
        if (b.type != "moof") continue;
        for (const auto& traf : boxes(d, b.body, b.start + b.size)) {
            if (traf.type != "traf") continue;
            auto fb = boxes(d, traf.body, traf.start + traf.size);
            const Box* tfhd = child(fb, "tfhd");
            if (!tfhd) fail("traf without tfhd");
            const uint32_t hf = rd32(d, tfhd->body) & 0xFFFFFF;
            Track& t = tracks.at(rd32(d, tfhd->body + 4));
            size_t at = tfhd->body + 8;
            uint64_t base = b.start; // default-base-is-moof
            if (hf & 0x1) { base = rd64(d, at); at += 8; }
            if (hf & 0x2) at += 4;
            uint32_t defDuration = 0, defSize = 0, defFlags = 0;
            if (hf & 0x8) { defDuration = rd32(d, at); at += 4; }
            if (hf & 0x10) { defSize = rd32(d, at); at += 4; }
            if (hf & 0x20) { defFlags = rd32(d, at); at += 4; }
            uint64_t pos = base;
            for (const auto& run : fb) {
                if (run.type != "trun") continue;
                const uint32_t rf = rd32(d, run.body) & 0xFFFFFF;
                const uint32_t count = rd32(d, run.body + 4);
                size_t p = run.body + 8;
                if (rf & 0x1) { pos = base + (int32_t)rd32(d, p); p += 4; }
                const bool hasFirst = (rf & 0x4) != 0;
                uint32_t firstFlags = defFlags;
                if (hasFirst) { firstFlags = rd32(d, p); p += 4; }
                for (uint32_t i = 0; i < count; i++) {
                    Sample s{};
                    s.duration = defDuration;
                    s.size = defSize;
                    s.flags = (i == 0 && hasFirst) ? firstFlags : defFlags;
                    if (rf & 0x100) { s.duration = rd32(d, p); p += 4; }
                    if (rf & 0x200) { s.size = rd32(d, p); p += 4; }
                    if (rf & 0x400) { s.flags = rd32(d, p); p += 4; }
                    if (rf & 0x800) { s.cto = (int32_t)rd32(d, p); p += 4; }
                    s.decode = t.samples.empty() ? 0 : t.samples.back().decode + t.samples.back().duration;
                    s.pos = (size_t)pos;
                    pos += s.size;
                    t.samples.push_back(s);
                }
            }
        }
    }
    return tracks;
}

// The sample description of each track (avcC, esds): every part must have the same, or one init
// segment cannot describe them all.
static std::vector<BYTE> sampleDescriptions(const std::vector<BYTE>& d) {
    std::vector<BYTE> out;
    std::vector<const char*> path = {"moov", "trak", "mdia", "minf", "stbl", "stsd"};
    std::function<void(size_t, size_t, size_t)> walk = [&](size_t from, size_t to, size_t depth) {
        for (const auto& b : boxes(d, from, to)) {
            if (b.type != path[depth]) continue;
            if (depth + 1 == path.size()) out.insert(out.end(), d.begin() + b.start, d.begin() + b.start + b.size);
            else walk(b.body, b.start + b.size, depth + 1);
        }
    };
    walk(0, d.size(), 0);
    return out;
}

// One HLS media segment: one moof (a `tfdt` per track, default-base-is-moof) and one mdat.
static std::vector<BYTE> segmentOf(const std::vector<BYTE>& d, const std::map<uint32_t, Track>& tracks,
                                   uint32_t sequence, double offsetSeconds) {
    auto buildMoof = [&](const std::vector<uint32_t>& offsets) {
        std::vector<BYTE> mfhd;
        put32(mfhd, 0);
        put32(mfhd, sequence);
        std::vector<BYTE> moofBody;
        putBox(moofBody, "mfhd", mfhd);
        size_t k = 0;
        for (const auto& [id, t] : tracks) {
            std::vector<BYTE> tfhd, tfdt, trun, traf;
            put32(tfhd, 0x020000); // default-base-is-moof
            put32(tfhd, t.id);
            put32(tfdt, 0x01000000); // version 1
            put64(tfdt, (uint64_t)(offsetSeconds * t.scale + 0.5));
            put32(trun, 0x01000F01); // version 1 (signed cto): offset, duration, size, flags, cto
            put32(trun, (uint32_t)t.samples.size());
            put32(trun, offsets[k++]);
            for (const Sample& s : t.samples) {
                put32(trun, s.duration);
                put32(trun, s.size);
                put32(trun, s.flags);
                put32(trun, (uint32_t)s.cto);
            }
            putBox(traf, "tfhd", tfhd);
            putBox(traf, "tfdt", tfdt);
            putBox(traf, "trun", trun);
            putBox(moofBody, "traf", traf);
        }
        std::vector<BYTE> moof;
        putBox(moof, "moof", moofBody);
        return moof;
    };
    const size_t moofSize = buildMoof(std::vector<uint32_t>(tracks.size(), 0)).size();
    std::vector<uint32_t> offsets;
    std::vector<BYTE> mdatBody;
    for (const auto& [id, t] : tracks) {
        offsets.push_back((uint32_t)(moofSize + 8 + mdatBody.size()));
        for (const Sample& s : t.samples) mdatBody.insert(mdatBody.end(), d.begin() + s.pos, d.begin() + s.pos + s.size);
    }
    std::vector<BYTE> segment = buildMoof(offsets);
    putBox(segment, "mdat", mdatBody);
    return segment;
}

// [moov] with an identity edit list (`edts` / `elst`: the whole media from its time 0) after each
// track's `tkhd`, as packagers write it. Without one, AVFoundation's HLS never presents the last
// video frame of the stream: it is not on screen at the end, nor after a seek into it.
static std::vector<BYTE> withEditLists(const std::vector<BYTE>& d, const Box& moov) {
    std::vector<BYTE> elst, edts, moovBody;
    put32(elst, 0);          // version 0
    put32(elst, 1);          // one entry:
    put32(elst, 0);          // segment duration 0: the whole media
    put32(elst, 0);          // media time 0
    put32(elst, 0x00010000); // rate 1.0
    putBox(edts, "elst", elst);
    for (const auto& b : boxes(d, moov.body, moov.start + moov.size)) {
        if (b.type != "trak") {
            moovBody.insert(moovBody.end(), d.begin() + b.start, d.begin() + b.start + b.size);
            continue;
        }
        std::vector<BYTE> trakBody;
        for (const auto& c : boxes(d, b.body, b.start + b.size)) {
            if (c.type == "edts") continue; // replaced
            trakBody.insert(trakBody.end(), d.begin() + c.start, d.begin() + c.start + c.size);
            if (c.type == "tkhd") putBox(trakBody, "edts", edts);
        }
        putBox(moovBody, "trak", trakBody);
    }
    std::vector<BYTE> out;
    putBox(out, "moov", moovBody);
    return out;
}

// The HLS fixture: colors-6s.mp4's picture and sound (the same numbered frames), as three 2 s fMP4
// segments. Each segment is its own encode, so it starts on a key frame wherever the encoder would
// put its others (it ignores a GOP size, and a forced key frame lands on whatever frame it is
// encoding); `hls-init.mp4` is the first encode's ftyp + moov. Three streams, each a master
// playlist (as streams are published: browsers want its CODECS, and FRAME-RATE is how a player
// learns the frame rate of fMP4 segments, whose init segment has no sample table) over a media
// playlist: `hls.m3u8` (ended), `hls-live.m3u8` (the same segments without an end: a live stream
// to the players) and `hls-broken.m3u8` (its second segment does not exist).
static void writeHls(const std::wstring& dir) {
    const int seconds = 6;
    const int parts = seconds / HLS_SEGMENT_SECONDS;
    std::string list;
    std::vector<BYTE> descriptions;
    BYTE avc[3] = {};
    for (int n = 0; n < parts; n++) {
        std::wstring tmp = dir + L"\\hls-part.tmp.mp4";
        Spec s{tmp, 320, 240, HLS_SEGMENT_SECONDS, true, 0};
        s.fragmented = true;
        s.firstSecond = n * HLS_SEGMENT_SECONDS;
        writeFile(s);
        const std::vector<BYTE> d = readFile(tmp);
        DeleteFileW(tmp.c_str());
        if (n == 0) {
            const auto top = boxes(d, 0, d.size());
            const Box* ftyp = child(top, "ftyp");
            const Box* moov = child(top, "moov");
            if (!ftyp || !moov) fail("no ftyp / moov");
            std::vector<BYTE> init(d.begin() + ftyp->start, d.begin() + ftyp->start + ftyp->size);
            const std::vector<BYTE> edited = withEditLists(d, *moov);
            init.insert(init.end(), edited.begin(), edited.end());
            writeBytes(dir + L"\\hls-init.mp4", init);
            descriptions = sampleDescriptions(d);
            // avcC: version, then profile, constraint flags and level (the CODECS attribute).
            const BYTE* found = std::search(d.data(), d.data() + d.size(), "avcC", "avcC" + 4);
            if (found == d.data() + d.size()) fail("no avcC");
            memcpy(avc, found + 5, 3);
        } else if (sampleDescriptions(d) != descriptions) {
            fail("the encodes describe their streams differently: one init segment cannot serve them all");
        }
        auto tracks = readSamples(d);
        for (const auto& [id, t] : tracks) {
            if (t.video && (t.samples.empty() || (t.samples[0].flags & 0x10000))) fail("a part does not start on a key frame");
        }
        char file[32];
        snprintf(file, sizeof file, "hls-%d.m4s", n);
        writeBytes(dir + L"\\" + std::wstring(file, file + strlen(file)),
                   segmentOf(d, tracks, (uint32_t)n + 1, (double)n * HLS_SEGMENT_SECONDS));
        char line[64];
        snprintf(line, sizeof line, "#EXTINF:%d.000,\n%s\n", HLS_SEGMENT_SECONDS, file);
        list += line;
    }
    char head[256];
    snprintf(head, sizeof head,
             "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:%d\n#EXT-X-MEDIA-SEQUENCE:0\n"
             "#EXT-X-INDEPENDENT-SEGMENTS\n#EXT-X-MAP:URI=\"hls-init.mp4\"\n",
             HLS_SEGMENT_SECONDS);
    auto stream = [&](const char* master, const char* media, const std::string& body) {
        writeText(dir + L"\\" + std::wstring(media, media + strlen(media)), std::string(head) + body);
        char text[384];
        snprintf(text, sizeof text,
                 "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n"
                 "#EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=320x240,FRAME-RATE=%u.000,"
                 "CODECS=\"avc1.%02x%02x%02x,mp4a.40.2\"\n%s\n",
                 FPS, avc[0], avc[1], avc[2], media);
        writeText(dir + L"\\" + std::wstring(master, master + strlen(master)), text);
    };
    stream("hls.m3u8", "hls-media-vod.m3u8", "#EXT-X-PLAYLIST-TYPE:VOD\n" + list + "#EXT-X-ENDLIST\n");
    stream("hls-live.m3u8", "hls-media-live.m3u8", list);
    std::string broken = list;
    broken.replace(broken.find("hls-1.m4s"), 9, "hls-gone.m4s");
    stream("hls-broken.m3u8", "hls-media-broken.m3u8", "#EXT-X-PLAYLIST-TYPE:VOD\n" + broken + "#EXT-X-ENDLIST\n");
}

// One HLS rendition: `<prefix>-init.mp4`, `<prefix>-<n>.m4s` (three 2 s segments, each its own
// encode) and the media playlist `<prefix>.m3u8`. Video only (width > 0, no audio) or audio only
// (width 0, a tone of [hz]). Returns the CODECS value of the rendition.
static std::string writeRendition(const std::wstring& dir, const std::string& prefix, int width, int height, double hz) {
    const int parts = 6 / HLS_SEGMENT_SECONDS;
    std::string list, codec;
    std::vector<BYTE> descriptions;
    for (int n = 0; n < parts; n++) {
        std::wstring tmp = dir + L"\\hls-part.tmp.mp4";
        Spec spec{tmp, width, height, HLS_SEGMENT_SECONDS, width == 0, 0};
        spec.fragmented = true;
        spec.firstSecond = n * HLS_SEGMENT_SECONDS;
        spec.toneHz = hz;
        writeFile(spec);
        const std::vector<BYTE> d = readFile(tmp);
        DeleteFileW(tmp.c_str());
        if (n == 0) {
            const auto top = boxes(d, 0, d.size());
            const Box* ftyp = child(top, "ftyp");
            const Box* moov = child(top, "moov");
            if (!ftyp || !moov) fail("no ftyp / moov");
            std::vector<BYTE> init(d.begin() + ftyp->start, d.begin() + ftyp->start + ftyp->size);
            const std::vector<BYTE> edited = withEditLists(d, *moov);
            init.insert(init.end(), edited.begin(), edited.end());
            writeBytes(dir + L"\\" + std::wstring(prefix.begin(), prefix.end()) + L"-init.mp4", init);
            descriptions = sampleDescriptions(d);
            if (width > 0) {
                const BYTE* found = std::search(d.data(), d.data() + d.size(), "avcC", "avcC" + 4);
                if (found == d.data() + d.size()) fail("no avcC");
                char c[32];
                snprintf(c, sizeof c, "avc1.%02x%02x%02x", found[5], found[6], found[7]);
                codec = c;
            } else {
                codec = "mp4a.40.2";
            }
        } else if (sampleDescriptions(d) != descriptions) {
            fail("the encodes describe their streams differently: one init segment cannot serve them all");
        }
        auto tracks = readSamples(d);
        char file[64];
        snprintf(file, sizeof file, "%s-%d.m4s", prefix.c_str(), n);
        writeBytes(dir + L"\\" + std::wstring(file, file + strlen(file)),
                   segmentOf(d, tracks, (uint32_t)n + 1, (double)n * HLS_SEGMENT_SECONDS));
        char line[96];
        snprintf(line, sizeof line, "#EXTINF:%d.000,\n%s\n", HLS_SEGMENT_SECONDS, file);
        list += line;
    }
    char head[256];
    snprintf(head, sizeof head,
             "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:%d\n#EXT-X-MEDIA-SEQUENCE:0\n"
             "#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-INDEPENDENT-SEGMENTS\n#EXT-X-MAP:URI=\"%s-init.mp4\"\n",
             HLS_SEGMENT_SECONDS, prefix.c_str());
    writeText(dir + L"\\" + std::wstring(prefix.begin(), prefix.end()) + L".m3u8", std::string(head) + list + "#EXT-X-ENDLIST\n");
    return codec;
}

// The tracks fixture, `hls-tracks.m3u8`: two video variants of the same numbered frames
// (320x240 and 640x480), two alternate audio tracks (English: the 440 Hz tone, French: 660 Hz)
// and WebVTT English subtitles whose cue at second s reads "en s", from s + 0.1 to s + 0.9.
static void writeTracksHls(const std::wstring& dir) {
    const std::string v240 = writeRendition(dir, "trk-v240", 320, 240, 0);
    const std::string v480 = writeRendition(dir, "trk-v480", 640, 480, 0);
    const std::string aac = writeRendition(dir, "trk-a-en", 0, 0, 440.0);
    writeRendition(dir, "trk-a-fr", 0, 0, 660.0);
    std::string subs = "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n";
    for (int n = 0; n < 3; n++) {
        std::string vtt = "WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000\n\n";
        for (int sec = n * 2; sec < n * 2 + 2; sec++) {
            char cue[96];
            snprintf(cue, sizeof cue, "00:00:%02d.100 --> 00:00:%02d.900\nen %d\n\n", sec, sec, sec);
            vtt += cue;
        }
        char file[32];
        snprintf(file, sizeof file, "trk-sub-en-%d.vtt", n);
        writeText(dir + L"\\" + std::wstring(file, file + strlen(file)), vtt);
        subs += "#EXTINF:2.000,\n" + std::string(file) + "\n";
    }
    writeText(dir + L"\\trk-sub-en.m3u8", subs + "#EXT-X-ENDLIST\n");
    char master[1024];
    snprintf(master, sizeof master,
             "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n"
             "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"English\",LANGUAGE=\"en\",DEFAULT=YES,AUTOSELECT=YES,URI=\"trk-a-en.m3u8\"\n"
             "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"Francais\",LANGUAGE=\"fr\",DEFAULT=NO,AUTOSELECT=YES,URI=\"trk-a-fr.m3u8\"\n"
             "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"English\",LANGUAGE=\"en\",DEFAULT=NO,AUTOSELECT=YES,FORCED=NO,URI=\"trk-sub-en.m3u8\"\n"
             "#EXT-X-STREAM-INF:BANDWIDTH=600000,RESOLUTION=320x240,FRAME-RATE=%u.000,CODECS=\"%s,%s\",AUDIO=\"aud\",SUBTITLES=\"subs\"\n"
             "trk-v240.m3u8\n"
             "#EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=640x480,FRAME-RATE=%u.000,CODECS=\"%s,%s\",AUDIO=\"aud\",SUBTITLES=\"subs\"\n"
             "trk-v480.m3u8\n",
             FPS, v240.c_str(), aac.c_str(), FPS, v480.c_str(), aac.c_str());
    writeText(dir + L"\\hls-tracks.m3u8", master);
}

// The codecs value of an H.264 rendition's init segment ("avc1.PPCCLL", from its avcC).
static std::string avcCodecOf(const std::vector<BYTE>& d) {
    const BYTE* found = std::search(d.data(), d.data() + d.size(), "avcC", "avcC" + 4);
    if (found == d.data() + d.size()) fail("no avcC");
    char c[32];
    snprintf(c, sizeof c, "avc1.%02x%02x%02x", found[5], found[6], found[7]);
    return c;
}

// One DASH Representation over a rendition written by writeRendition (`<prefix>-init.mp4`,
// `<prefix>-<n>.m4s`), segment [missing] replaced by a file that does not exist.
static std::string dashRepresentation(const std::string& prefix, const std::string& attributes, int timescale,
                                      int missing = -1) {
    std::string r = "      <Representation id=\"" + prefix + "\" " + attributes + ">\n";
    r += "        <SegmentList timescale=\"" + std::to_string(timescale) + "\" duration=\"" +
         std::to_string(timescale * HLS_SEGMENT_SECONDS) + "\">\n";
    r += "          <Initialization sourceURL=\"" + prefix + "-init.mp4\"/>\n";
    for (int n = 0; n < 6 / HLS_SEGMENT_SECONDS; n++) {
        r += "          <SegmentURL media=\"" + prefix + (n == missing ? std::string("-gone") : "-" + std::to_string(n)) +
             ".m4s\"/>\n";
    }
    return r + "        </SegmentList>\n      </Representation>\n";
}

// The DASH fixtures, over the tracks fixture's renditions (DASH players want video and audio
// apart): `dash.mpd` (the 320x240 numbered frames and the English tone, as `hls.m3u8`),
// `dash-tracks.mpd` (both variants, both languages, the English subtitles as one WebVTT file:
// `trk-sub-en.vtt`) and `dash-broken.mpd` (its second video segment does not exist).
static void writeDash(const std::wstring& dir) {
    const std::string v240 = avcCodecOf(readFile(dir + L"\\trk-v240-init.mp4"));
    const std::string v480 = avcCodecOf(readFile(dir + L"\\trk-v480-init.mp4"));
    std::string vtt = "WEBVTT\n\n";
    for (int sec = 0; sec < 6; sec++) {
        char cue[96];
        snprintf(cue, sizeof cue, "00:00:%02d.100 --> 00:00:%02d.900\nen %d\n\n", sec, sec, sec);
        vtt += cue;
    }
    writeText(dir + L"\\trk-sub-en.vtt", vtt);
    const std::string head =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
        "<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" profiles=\"urn:mpeg:dash:profile:isoff-live:2011\" "
        "type=\"static\" mediaPresentationDuration=\"PT6S\" minBufferTime=\"PT2S\">\n"
        "  <Period id=\"0\" start=\"PT0S\">\n";
    const std::string tail = "  </Period>\n</MPD>\n";
    const std::string video = "    <AdaptationSet id=\"0\" contentType=\"video\" mimeType=\"video/mp4\" "
                              "segmentAlignment=\"true\" startWithSAP=\"1\" frameRate=\"" + std::to_string(FPS) + "\">\n";
    const auto v240Rep = [&](int missing) {
        return dashRepresentation("trk-v240", "codecs=\"" + v240 + "\" width=\"320\" height=\"240\" bandwidth=\"600000\"",
                                  30000, missing);
    };
    const auto audio = [&](int id, const std::string& lang, const std::string& prefix) {
        return "    <AdaptationSet id=\"" + std::to_string(id) + "\" contentType=\"audio\" mimeType=\"audio/mp4\" lang=\"" +
               lang + "\" segmentAlignment=\"true\" startWithSAP=\"1\">\n" +
               "      <Role schemeIdUri=\"urn:mpeg:dash:role:2011\" value=\"" + (id == 1 ? "main" : "alternate") +
               "\"/>\n" +
               dashRepresentation(prefix, "codecs=\"mp4a.40.2\" audioSamplingRate=\"48000\" bandwidth=\"128000\"", 48000) +
               "    </AdaptationSet>\n";
    };
    writeText(dir + L"\\dash.mpd", head + video + v240Rep(-1) + "    </AdaptationSet>\n" + audio(1, "en", "trk-a-en") + tail);
    // Timed metadata: three markers, at 1 s, 2.5 s and 4 s, reading "one", "two", "three".
    const std::string events =
        "    <EventStream schemeIdUri=\"urn:nucleus:conformance\" value=\"marker\" timescale=\"1000\">\n"
        "      <Event presentationTime=\"1000\" duration=\"500\" id=\"1\">one</Event>\n"
        "      <Event presentationTime=\"2500\" duration=\"500\" id=\"2\">two</Event>\n"
        "      <Event presentationTime=\"4000\" duration=\"500\" id=\"3\">three</Event>\n"
        "    </EventStream>\n";
    writeText(dir + L"\\dash-events.mpd",
              head + events + video + v240Rep(-1) + "    </AdaptationSet>\n" + audio(1, "en", "trk-a-en") + tail);
    writeText(dir + L"\\dash-broken.mpd",
              head + video + v240Rep(1) + "    </AdaptationSet>\n" + audio(1, "en", "trk-a-en") + tail);
    writeText(dir + L"\\dash-tracks.mpd",
              head + video + v240Rep(-1) +
                  dashRepresentation("trk-v480", "codecs=\"" + v480 + "\" width=\"640\" height=\"480\" bandwidth=\"1500000\"",
                                     30000) +
                  "    </AdaptationSet>\n" + audio(1, "en", "trk-a-en") + audio(2, "fr", "trk-a-fr") +
                  "    <AdaptationSet id=\"3\" contentType=\"text\" mimeType=\"text/vtt\" lang=\"en\">\n"
                  "      <Representation id=\"trk-sub-en\" bandwidth=\"256\"><BaseURL>trk-sub-en.vtt</BaseURL></Representation>\n"
                  "    </AdaptationSet>\n" +
                  tail);
}

static std::string hexOf(const BYTE* p, size_t n) {
    std::string out;
    char b[3];
    for (size_t i = 0; i < n; i++) {
        snprintf(b, sizeof b, "%02X", p[i]);
        out += b;
    }
    return out;
}

// Smooth Streaming's CodecPrivateData of an H.264 init segment: its SPS and PPS in Annex B.
static std::string avcPrivateDataOf(const std::vector<BYTE>& d) {
    const BYTE* c = std::search(d.data(), d.data() + d.size(), "avcC", "avcC" + 4);
    if (c == d.data() + d.size()) fail("no avcC");
    const BYTE* p = c + 4 + 5;  // version, profile, compatibility, level, NAL length size
    std::string out;
    for (int set = 0; set < 2; set++) {
        int count = set == 0 ? (*p++ & 0x1F) : *p++;
        for (int i = 0; i < count; i++) {
            const size_t len = (size_t)(p[0] << 8 | p[1]);
            p += 2;
            out += "00000001" + hexOf(p, len);
            p += len;
        }
    }
    return out;
}

// The AudioSpecificConfig of an AAC init segment (its esds DecoderSpecificInfo), as hex.
static std::string aacPrivateDataOf(const std::vector<BYTE>& d) {
    const BYTE* e = std::search(d.data(), d.data() + d.size(), "esds", "esds" + 4);
    if (e == d.data() + d.size()) fail("no esds");
    for (const BYTE* p = e + 8; p + 2 < d.data() + d.size(); p++) {
        if (*p != 0x05) continue;  // DecoderSpecificInfo tag
        const BYTE* q = p + 1;
        size_t len = 0;
        for (int i = 0; i < 4; i++) {
            len = len << 7 | (*q & 0x7F);
            if (!(*q++ & 0x80)) break;
        }
        if (len >= 2 && len <= 5) return hexOf(q, len);
    }
    fail("no AudioSpecificConfig");
    return {};
}

// The Smooth Streaming fixture, `smooth.ism/Manifest`: the tracks fixture's 320x240 numbered frames
// and English tone, their segments copied to `QualityLevels(<bitrate>)/Fragments(<type>=<start>)`
// (Smooth Streaming fragments are moof + mdat, the init built by the player from the manifest), and
// `smooth-broken.ism/Manifest`, whose second video fragment does not exist.
static void writeSmooth(const std::wstring& dir) {
    const std::string video = avcPrivateDataOf(readFile(dir + L"\\trk-v240-init.mp4"));
    const std::vector<BYTE> audioInit = readFile(dir + L"\\trk-a-en-init.mp4");
    const std::string audio = aacPrivateDataOf(audioInit);
    const int asc = std::stoi(audio.substr(0, 4), nullptr, 16);
    const int channels = (asc >> 3) & 0x0F;
    const int parts = 6 / HLS_SEGMENT_SECONDS;
    for (const wchar_t* name : {L"smooth.ism", L"smooth-broken.ism"}) {
        const bool broken = std::wstring(name) == L"smooth-broken.ism";
        const std::wstring root = dir + L"\\" + name;
        CreateDirectoryW(root.c_str(), nullptr);
        CreateDirectoryW((root + L"\\QualityLevels(600000)").c_str(), nullptr);
        CreateDirectoryW((root + L"\\QualityLevels(128000)").c_str(), nullptr);
        for (int n = 0; n < parts; n++) {
            if (!(broken && n == 1)) {
                writeBytes(root + L"\\QualityLevels(600000)\\Fragments(video=" + std::to_wstring(n * 30000 * HLS_SEGMENT_SECONDS) + L")",
                           readFile(dir + L"\\trk-v240-" + std::to_wstring(n) + L".m4s"));
            }
            writeBytes(root + L"\\QualityLevels(128000)\\Fragments(audio=" + std::to_wstring(n * 48000 * HLS_SEGMENT_SECONDS) + L")",
                       readFile(dir + L"\\trk-a-en-" + std::to_wstring(n) + L".m4s"));
        }
        std::string chunksV, chunksA;
        for (int n = 0; n < parts; n++) {
            chunksV += "    <c t=\"" + std::to_string(n * 30000 * HLS_SEGMENT_SECONDS) + "\" d=\"" + std::to_string(30000 * HLS_SEGMENT_SECONDS) + "\"/>\n";
            chunksA += "    <c t=\"" + std::to_string(n * 48000 * HLS_SEGMENT_SECONDS) + "\" d=\"" + std::to_string(48000 * HLS_SEGMENT_SECONDS) + "\"/>\n";
        }
        const std::string manifest =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
            "<SmoothStreamingMedia MajorVersion=\"2\" MinorVersion=\"0\" TimeScale=\"10000000\" Duration=\"60000000\">\n"
            "  <StreamIndex Type=\"video\" Name=\"video\" Chunks=\"3\" QualityLevels=\"1\" TimeScale=\"30000\" "
            "MaxWidth=\"320\" MaxHeight=\"240\" DisplayWidth=\"320\" DisplayHeight=\"240\" "
            "Url=\"QualityLevels({bitrate})/Fragments(video={start time})\">\n"
            "    <QualityLevel Index=\"0\" Bitrate=\"600000\" FourCC=\"H264\" MaxWidth=\"320\" MaxHeight=\"240\" "
            "CodecPrivateData=\"" + video + "\"/>\n" + chunksV +
            "  </StreamIndex>\n"
            "  <StreamIndex Type=\"audio\" Name=\"audio\" Language=\"en\" Chunks=\"3\" QualityLevels=\"1\" TimeScale=\"48000\" "
            "Url=\"QualityLevels({bitrate})/Fragments(audio={start time})\">\n"
            "    <QualityLevel Index=\"0\" Bitrate=\"128000\" FourCC=\"AACL\" SamplingRate=\"48000\" Channels=\"" +
            std::to_string(channels) + "\" BitsPerSample=\"16\" PacketSize=\"4\" AudioTag=\"255\" CodecPrivateData=\"" + audio + "\"/>\n" +
            chunksA +
            "  </StreamIndex>\n"
            "</SmoothStreamingMedia>\n";
        writeText(root + L"\\Manifest", manifest);
    }
}

// An ID3v2.4 tag holding one TXXX frame: [description] = [value], UTF-8.
static std::vector<BYTE> id3Txxx(const std::string& description, const std::string& value) {
    std::vector<BYTE> body = {0x03};  // UTF-8
    body.insert(body.end(), description.begin(), description.end());
    body.push_back(0);
    body.insert(body.end(), value.begin(), value.end());
    auto syncsafe = [](std::vector<BYTE>& out, uint32_t v) {
        for (int shift = 21; shift >= 0; shift -= 7) out.push_back((BYTE)((v >> shift) & 0x7F));
    };
    std::vector<BYTE> frame = {'T', 'X', 'X', 'X'};
    syncsafe(frame, (uint32_t)body.size());
    frame.push_back(0);
    frame.push_back(0);
    frame.insert(frame.end(), body.begin(), body.end());
    std::vector<BYTE> tag = {'I', 'D', '3', 4, 0, 0};
    syncsafe(tag, (uint32_t)frame.size());
    tag.insert(tag.end(), frame.begin(), frame.end());
    return tag;
}

// A version 1 `emsg` box: [message] at [timeMs] for [durationMs], scheme [scheme] (timescale 1000).
static std::vector<BYTE> emsgBox(const std::string& scheme, uint32_t timeMs, uint32_t durationMs, uint32_t id,
                                 const std::vector<BYTE>& message) {
    std::vector<BYTE> body = {1, 0, 0, 0};
    auto u32 = [&](uint32_t v) { for (int i = 3; i >= 0; i--) body.push_back((BYTE)(v >> (8 * i))); };
    u32(1000);
    u32(0);
    u32(timeMs);  // presentation_time, 64 bits
    u32(durationMs);
    u32(id);
    body.insert(body.end(), scheme.begin(), scheme.end());
    body.push_back(0);
    body.push_back(0);  // value: empty
    body.insert(body.end(), message.begin(), message.end());
    std::vector<BYTE> box;
    const uint32_t size = (uint32_t)body.size() + 8;
    for (int i = 3; i >= 0; i--) box.push_back((BYTE)(size >> (8 * i)));
    box.insert(box.end(), {'e', 'm', 's', 'g'});
    box.insert(box.end(), body.begin(), body.end());
    return box;
}

// Timed ID3 in HLS, `hls-id3.m3u8`: `hls.m3u8` whose segments start with an `emsg` box carrying an
// ID3 TXXX frame (the scheme ExoPlayer and hls.js read): "nucleus" = "one" at 1 s, "two" at 2.5 s,
// "three" at 4 s, 500 ms each. The moof offsets are relative to the moof: prepending is enough.
static void writeHlsId3(const std::wstring& dir) {
    const char* values[] = {"one", "two", "three"};
    const uint32_t times[] = {1000, 2500, 4000};
    for (int n = 0; n < 3; n++) {
        std::vector<BYTE> segment = emsgBox("https://aomedia.org/emsg/ID3", times[n], 500, (uint32_t)n + 1,
                                            id3Txxx("nucleus", values[n]));
        const std::vector<BYTE> media = readFile(dir + L"\\hls-" + std::to_wstring(n) + L".m4s");
        segment.insert(segment.end(), media.begin(), media.end());
        writeBytes(dir + L"\\hls-id3-" + std::to_wstring(n) + L".m4s", segment);
    }
    auto text = [&](const wchar_t* name) {
        const std::vector<BYTE> d = readFile(dir + L"\\" + name);
        return std::string(d.begin(), d.end());
    };
    std::string media = text(L"hls-media-vod.m3u8");
    for (int n = 0; n < 3; n++) {
        const std::string from = "hls-" + std::to_string(n) + ".m4s";
        media.replace(media.find(from), from.size(), "hls-id3-" + std::to_string(n) + ".m4s");
    }
    writeText(dir + L"\\hls-media-id3.m3u8", media);
    std::string master = text(L"hls.m3u8");
    master.replace(master.find("hls-media-vod.m3u8"), 18, "hls-media-id3.m3u8");
    writeText(dir + L"\\hls-id3.m3u8", master);
}

int wmain(int argc, wchar_t** argv) {
    std::wstring dir = argc > 1 ? argv[1] : L".";
    CHECK(CoInitializeEx(nullptr, COINIT_MULTITHREADED));
    CHECK(MFStartup(MF_VERSION));
    if (argc > 2 && std::wstring(argv[2]) == L"dash") {
        writeDash(dir);
        writeSmooth(dir);
        MFShutdown();
        CoUninitialize();
        return 0;
    }
    if (argc > 2 && std::wstring(argv[2]) == L"tracks") {
        writeTracksHls(dir);
        writeDash(dir);
        writeSmooth(dir);
        MFShutdown();
        CoUninitialize();
        return 0;
    }
    if (argc > 2 && std::wstring(argv[2]) == L"hls") {
        writeHls(dir);
        writeHlsId3(dir);
        MFShutdown();
        CoUninitialize();
        return 0;
    }
    if (argc > 2 && std::wstring(argv[2]) == L"id3") {
        writeHlsId3(dir);
        MFShutdown();
        CoUninitialize();
        return 0;
    }
    if (argc > 2 && std::wstring(argv[2]) == L"audio") {
        writeAudioFormats(dir);
        MFShutdown();
        CoUninitialize();
        return 0;
    }
    const Spec specs[] = {
        {dir + L"\\colors-6s.mp4", 320, 240, 6, true, 0},
        {dir + L"\\portrait-2s.mp4", 240, 320, 2, true, 5},
        {dir + L"\\video-only-3s.mp4", 320, 180, 3, false, 2},
        {dir + L"\\audio-only-3s.m4a", 0, 0, 3, true, 0},
        {dir + L"\\long-60s.mp4", 320, 240, 60, true, 0},
        // Stored landscape, shown portrait: the track says "rotate 90" (ComposeMediaPlayer#202).
        {dir + L"\\rotated-2s.mp4", 320, 240, 2, false, 1, 90},
        // Windows Media (ComposeMediaPlayer#254); video only, the WMA encoder wants an enumerated type.
        {dir + L"\\colors-2s.wmv", 320, 240, 2, false, 3, 0, true},
    };
    for (const auto& s : specs) writeFile(s);
    writeAudioFormats(dir);
    writeHls(dir);
    writeHlsId3(dir);
    writeTracksHls(dir);
    writeDash(dir);
    writeSmooth(dir);

    // Not a media file at all, under a media extension.
    std::wstring corrupt = dir + L"\\corrupt.mp4";
    HANDLE h = CreateFileW(corrupt.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, 0, nullptr);
    std::vector<BYTE> junk(4096);
    for (size_t i = 0; i < junk.size(); i++) junk[i] = (BYTE)(i * 2654435761u >> 24);
    DWORD written = 0;
    WriteFile(h, junk.data(), (DWORD)junk.size(), &written, nullptr);
    CloseHandle(h);
    wprintf(L"wrote %ls\n", corrupt.c_str());

    MFShutdown();
    CoUninitialize();
    return 0;
}
