// Generates the media-player conformance fixtures with Media Foundation's SinkWriter
// (H.264 + AAC in MP4, AAC in M4A). Run once on Windows; the outputs are committed in
// media-player/fixtures/ and shared by every platform's conformance runner.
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
#include <cmath>
#include <cstdio>
#include <cstdint>
#include <vector>
#include <string>
#include <climits>

#pragma comment(lib, "mfplat.lib")
#pragma comment(lib, "mfreadwrite.lib")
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
};

static void writeFile(const Spec& s) {
    Com<IMFSinkWriter> writer;
    Com<IMFAttributes> attrs;
    CHECK(MFCreateAttributes(&attrs, 1));
    CHECK(attrs->SetUINT32(MF_READWRITE_ENABLE_HARDWARE_TRANSFORMS, FALSE));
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
        CHECK(MFCreateMediaType(&out));
        CHECK(out->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Audio));
        CHECK(out->SetGUID(MF_MT_SUBTYPE, MFAudioFormat_AAC));
        CHECK(out->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, 16));
        CHECK(out->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, SAMPLE_RATE));
        CHECK(out->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS, CHANNELS));
        CHECK(out->SetUINT32(MF_MT_AUDIO_AVG_BYTES_PER_SECOND, 16000));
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
            uint32_t rgb = SEGMENTS[(s.colourOffset + f / (int)FPS) % SEGMENT_COUNT];
            Com<IMFMediaBuffer> buf;
            CHECK(MFCreateMemoryBuffer(bytes, &buf));
            BYTE* data = nullptr;
            CHECK(buf->Lock(&data, nullptr, nullptr));
            uint32_t* px = reinterpret_cast<uint32_t*>(data);
            paintFrame(px, s.width, s.height, rgb, f);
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
                double t = (double)(c * chunk + i) / SAMPLE_RATE;
                int16_t v = (int16_t)(8192.0 * sin(2.0 * 3.14159265358979 * 440.0 * t));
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

int wmain(int argc, wchar_t** argv) {
    std::wstring dir = argc > 1 ? argv[1] : L".";
    CHECK(CoInitializeEx(nullptr, COINIT_MULTITHREADED));
    CHECK(MFStartup(MF_VERSION));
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
