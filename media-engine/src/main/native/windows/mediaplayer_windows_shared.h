// What mediaplayer_windows.cpp (the IMFMediaEngine sessions) shares with
// sample_renderer_windows.cpp (the demuxed sessions' renderer): the process-wide D3D11 device,
// the JNI environment of the calling thread and the trace switch. Both live in one DLL.
#pragma once

#include <windows.h>
#include <d3d11.h>
#include <mfidl.h>
#include <wrl/client.h>
#include <jni.h>

#include <memory>

// One D3D11 device per process (video support, multithread-protected), with its DXGI device
// manager for the decoders.
struct NmDevice {
    Microsoft::WRL::ComPtr<ID3D11Device> device;
    Microsoft::WRL::ComPtr<ID3D11DeviceContext> context;
    Microsoft::WRL::ComPtr<IMFDXGIDeviceManager> manager;
};

// The shared device, created or replaced (after a device removal) on demand; null with *hr set.
std::shared_ptr<NmDevice> nmAcquireDevice(HRESULT* hr);

// The calling thread's env, attaching it as a daemon when it is a native thread.
JNIEnv* nmEnv();

// Detaches the calling native thread from the JVM (end of a thread nmEnv attached).
void nmDetach();

// NUCLEUS_MEDIA_TRACE=1.
bool nmTrace();

// sample_renderer_windows.cpp: resolves WindowsSampleBridge's callbacks; false when they are missing.
bool nmSampleRendererOnLoad(JNIEnv* e);

// Sample renderers not yet released (counted with the sessions by nLiveSessions).
int nmSampleRendererLive();
