#include <windows.h>
#include <wrl/client.h>
#include <mfapi.h>
#include <mferror.h>
#include <mftransform.h>
#include <mfidl.h>
#include <mfvirtualcamera.h>
#include <wmcodecdsp.h>
#include <d3d11.h>
#include <algorithm>
#include <cstring>
#include <memory>
#include <vector>
#include "shared-memory-queue.h"
#include "mf-camera-id.hpp"

using Microsoft::WRL::ComPtr;
#define API extern "C" __declspec(dllexport)
constexpr unsigned cameraWidth = 1920, cameraHeight = 1080;
constexpr unsigned cameraPixels = cameraWidth * cameraHeight;
constexpr unsigned maxDimension = 4096;

struct Decoder {
    ComPtr<IMFDXGIDeviceManager> manager;
    ComPtr<IMFTransform> transform;
    ComPtr<IMFMediaType> output;
    unsigned width = 0, height = 0, visibleWidth = 0, visibleHeight = 0, matrix = 0, range = 0;
    LONGLONG sampleDuration = 333333;
    bool hardware = false;

    HRESULT SelectOutput() {
        for (DWORD i = 0;; ++i) {
            ComPtr<IMFMediaType> type;
            HRESULT hr = transform->GetOutputAvailableType(0, i, &type);
            if (FAILED(hr)) return hr;
            GUID subtype{};
            type->GetGUID(MF_MT_SUBTYPE, &subtype);
            if (subtype != MFVideoFormat_NV12) continue;
            hr = transform->SetOutputType(0, type.Get(), 0);
            if (FAILED(hr)) return hr;
            hr = MFGetAttributeSize(type.Get(), MF_MT_FRAME_SIZE, &width, &height);
            if (FAILED(hr) || !width || !height || width > maxDimension || height > maxDimension ||
                (width | height) & 1) return MF_E_INVALIDMEDIATYPE;
            visibleWidth = width;
            visibleHeight = height;
            MFVideoArea aperture{};
            if (SUCCEEDED(type->GetBlob(MF_MT_MINIMUM_DISPLAY_APERTURE, reinterpret_cast<UINT8*>(&aperture),
                sizeof(aperture), nullptr)) && !aperture.OffsetX.value && !aperture.OffsetY.value &&
                aperture.Area.cx > 0 && aperture.Area.cy > 0 &&
                static_cast<unsigned>(aperture.Area.cx) <= width &&
                static_cast<unsigned>(aperture.Area.cy) <= height) {
                visibleWidth = aperture.Area.cx & ~1;
                visibleHeight = aperture.Area.cy & ~1;
            }
            matrix = MFGetAttributeUINT32(type.Get(), MF_MT_YUV_MATRIX, width >= 1280 ? MFVideoTransferMatrix_BT709 : MFVideoTransferMatrix_BT601);
            range = MFGetAttributeUINT32(type.Get(), MF_MT_VIDEO_NOMINAL_RANGE, MFNominalRange_16_235);
            output = type;
            return S_OK;
        }
    }

    HRESULT Start(unsigned w, unsigned h, unsigned fps, bool useGpu) {
        HRESULT hr = CoCreateInstance(CLSID_CMSH264DecoderMFT, nullptr, CLSCTX_INPROC_SERVER,
            IID_PPV_ARGS(&transform));
        if (FAILED(hr)) return hr;
        ComPtr<IMFAttributes> attrs;
        if (SUCCEEDED(transform->GetAttributes(&attrs))) attrs->SetUINT32(MF_LOW_LATENCY, TRUE);
        if (useGpu) {
            if (!attrs || !MFGetAttributeUINT32(attrs.Get(), MF_SA_D3D11_AWARE, FALSE)) return E_NOINTERFACE;
            ComPtr<ID3D11Device> device;
            hr = D3D11CreateDevice(nullptr, D3D_DRIVER_TYPE_HARDWARE, nullptr,
                D3D11_CREATE_DEVICE_VIDEO_SUPPORT | D3D11_CREATE_DEVICE_BGRA_SUPPORT, nullptr, 0,
                D3D11_SDK_VERSION, &device, nullptr, nullptr);
            if (FAILED(hr)) return hr;
            UINT token = 0;
            hr = MFCreateDXGIDeviceManager(&token, &manager);
            if (FAILED(hr)) return hr;
            hr = manager->ResetDevice(device.Get(), token);
            if (FAILED(hr)) return hr;
            hr = transform->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, reinterpret_cast<ULONG_PTR>(manager.Get()));
            if (FAILED(hr)) return hr;
        }

        ComPtr<IMFMediaType> input;
        if (FAILED(hr = MFCreateMediaType(&input))) return hr;
        input->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
        input->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_H264);
        MFSetAttributeSize(input.Get(), MF_MT_FRAME_SIZE, w, h);
        fps = std::clamp(fps, 15u, 60u);
        sampleDuration = 10000000 / fps;
        MFSetAttributeRatio(input.Get(), MF_MT_FRAME_RATE, fps, 1);
        input->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
        if (FAILED(hr = transform->SetInputType(0, input.Get(), 0))) return hr;
        if (FAILED(hr = SelectOutput())) return hr;
        if (FAILED(hr = transform->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0))) return hr;
        return transform->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
    }
};

API HRESULT ll_initialize() {
    return MFStartup(MF_VERSION, MFSTARTUP_LITE);
}

API HRESULT ll_mf_camera_change(BOOL remove) {
    HMODULE library = LoadLibraryExW(L"mfsensorgroup.dll", nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32);
    if (!library) return HRESULT_FROM_WIN32(GetLastError());
    auto create = reinterpret_cast<decltype(&MFCreateVirtualCamera)>(GetProcAddress(library, "MFCreateVirtualCamera"));
    if (!create) {
        FreeLibrary(library);
        return E_NOTIMPL;
    }
    ComPtr<IMFVirtualCamera> camera;
    HRESULT hr = create(MFVirtualCameraType_SoftwareCameraSource, MFVirtualCameraLifetime_System,
        MFVirtualCameraAccess_AllUsers, LL_MF_FRIENDLY_NAME, LL_MF_SOURCE_ID, nullptr, 0, &camera);
    if (SUCCEEDED(hr)) hr = remove ? camera->Remove() : camera->Start(nullptr);
    camera.Reset();
    FreeLibrary(library);
    return hr;
}

API int ll_mf_camera_present() {
    ComPtr<IMFAttributes> attributes;
    if (FAILED(MFCreateAttributes(&attributes, 1))) return 0;
    if (FAILED(attributes->SetGUID(MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE, MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_GUID)))
        return 0;
    IMFActivate** devices = nullptr;
    UINT32 count = 0;
    if (FAILED(MFEnumDeviceSources(attributes.Get(), &devices, &count))) return 0;
    int found = 0;
    for (UINT32 i = 0; i < count; ++i) {
        wchar_t name[256]{};
        if (SUCCEEDED(devices[i]->GetString(MF_DEVSOURCE_ATTRIBUTE_FRIENDLY_NAME, name, 256, nullptr)) &&
            (wcscmp(name, LL_MF_FRIENDLY_NAME) == 0 || wcscmp(name, LL_MF_FRIENDLY_NAME L" (Windows Virtual Camera)") == 0))
            found = 1;
        devices[i]->Release();
    }
    CoTaskMemFree(devices);
    return found;
}

API HRESULT ll_decoder_create(unsigned width, unsigned height, unsigned fps, int gpu, Decoder** decoder) {
    *decoder = nullptr;
    auto instance = std::make_unique<Decoder>();
    HRESULT hr = instance->Start(width, height, fps, gpu != 0);
    if (SUCCEEDED(hr)) *decoder = instance.release();
    return hr;
}

API void ll_decoder_destroy(Decoder* decoder) { delete decoder; }

API HRESULT ll_decoder_flush(Decoder* decoder) {
    HRESULT hr = decoder->transform->ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
    if (FAILED(hr)) return hr;
    return decoder->transform->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
}

API HRESULT ll_decoder_push(Decoder* decoder, const BYTE* bytes, DWORD length, LONGLONG time, BOOL key) {
    ComPtr<IMFSample> sample;
    ComPtr<IMFMediaBuffer> buffer;
    HRESULT hr;
    if (FAILED(hr = MFCreateSample(&sample)) || FAILED(hr = MFCreateMemoryBuffer(length, &buffer))) return hr;
    BYTE* target = nullptr;
    if (FAILED(hr = buffer->Lock(&target, nullptr, nullptr))) return hr;
    memcpy(target, bytes, length);
    buffer->Unlock();
    buffer->SetCurrentLength(length);
    sample->AddBuffer(buffer.Get());
    sample->SetSampleTime(time);
    sample->SetSampleDuration(decoder->sampleDuration);
    if (key) sample->SetUINT32(MFSampleExtension_CleanPoint, TRUE);
    return decoder->transform->ProcessInput(0, sample.Get(), 0);
}

// A successful result contains packed NV12 at the decoded stride.
API HRESULT ll_decoder_read(Decoder* decoder, BYTE* bytes, DWORD capacity, unsigned* geometry) {
    for (int attempt = 0; attempt < 4; ++attempt) {
        MFT_OUTPUT_STREAM_INFO info{};
        HRESULT hr = decoder->transform->GetOutputStreamInfo(0, &info);
        if (FAILED(hr)) return hr;
        ComPtr<IMFSample> owned;
        if (!(info.dwFlags & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES))) {
            ComPtr<IMFMediaBuffer> buffer;
            if (FAILED(hr = MFCreateSample(&owned)) ||
                FAILED(hr = MFCreateAlignedMemoryBuffer(info.cbSize, info.cbAlignment ? info.cbAlignment - 1 : 0, &buffer)))
                return hr;
            if (FAILED(hr = owned->AddBuffer(buffer.Get()))) return hr;
        }
        MFT_OUTPUT_DATA_BUFFER data{};
        data.pSample = owned.Get();
        DWORD status = 0;
        hr = decoder->transform->ProcessOutput(0, 1, &data, &status);
        if (data.pEvents) data.pEvents->Release();
        if (data.pSample != owned.Get()) owned.Attach(data.pSample);
        if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) return S_FALSE;
        if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
            if (FAILED(hr = decoder->SelectOutput())) return hr;
            continue;
        }
        if (FAILED(hr)) return hr;
        if (!owned || (data.dwStatus & MFT_OUTPUT_DATA_BUFFER_NO_SAMPLE) == MFT_OUTPUT_DATA_BUFFER_NO_SAMPLE)
            return S_FALSE;

        ComPtr<IMFMediaBuffer> buffer;
        if (FAILED(hr = owned->GetBufferByIndex(0, &buffer))) return hr;
        ComPtr<IMF2DBuffer> surface;
        ComPtr<IMFDXGIBuffer> dxgi;
        bool gpu = SUCCEEDED(buffer.As(&dxgi));
        DWORD expected = decoder->width * decoder->height * 3 / 2;
        if (expected > capacity) return MF_E_BUFFERTOOSMALL;
        if (SUCCEEDED(buffer.As(&surface))) {
            DWORD compact = 0;
            if (FAILED(hr = surface->GetContiguousLength(&compact))) return hr;
            if (compact != expected) return MF_E_INVALIDMEDIATYPE;
            if (FAILED(hr = surface->ContiguousCopyTo(bytes, expected))) return hr;
        } else {
            BYTE* source = nullptr;
            DWORD length = 0;
            if (FAILED(hr = buffer->Lock(&source, nullptr, &length))) return hr;
            if (length >= expected) memcpy(bytes, source, expected);
            buffer->Unlock();
            if (length < expected) return MF_E_INVALIDMEDIATYPE;
        }
        geometry[0] = decoder->width;
        geometry[1] = decoder->height;
        geometry[2] = decoder->visibleWidth;
        geometry[3] = decoder->visibleHeight;
        geometry[4] = decoder->matrix;
        geometry[5] = decoder->range;
        geometry[6] = gpu;
        return S_OK;
    }
    return MF_E_INVALIDMEDIATYPE;
}

API video_queue_t* ll_camera_open() { return video_queue_create(cameraWidth, cameraHeight, 333333); }
API void ll_camera_close(video_queue_t* camera) { video_queue_close(camera); }

static int Clamp(int value, int lo, int hi) { return std::clamp(value, lo, hi); }

API void ll_present(video_queue_t* camera, const BYTE* source, unsigned* geom, int rotation,
    BOOL mirror, BYTE* preview, BYTE* canvas) {
    unsigned pitch = geom[0], height = geom[1], w = geom[2], h = geom[3];
    bool portrait = rotation & 1;
    unsigned rw = portrait ? h : w, rh = portrait ? w : h;
    unsigned scaledW = cameraWidth, scaledH = cameraHeight;
    if (rw * cameraHeight > rh * cameraWidth)
        scaledH = (cameraWidth * rh / rw) & ~1u;
    else
        scaledW = (cameraHeight * rw / rh) & ~1u;
    unsigned offsetX = ((cameraWidth - scaledW) / 2) & ~1u;
    unsigned offsetY = ((cameraHeight - scaledH) / 2) & ~1u;
    geom[7] = offsetX;
    geom[8] = offsetY;
    geom[9] = scaledW;
    geom[10] = scaledH;
    auto chroma = source + pitch * height;
    bool full = geom[5] == MFNominalRange_0_255;
    bool bt709 = geom[4] == MFVideoTransferMatrix_BT709;
    auto locate = [&](unsigned x, unsigned y, unsigned& sx, unsigned& sy) {
        if (mirror) x = rw - 1 - x;
        switch (rotation) {
        case 1: sx = y; sy = h - 1 - x; break;
        case 2: sx = w - 1 - x; sy = h - 1 - y; break;
        case 3: sx = w - 1 - y; sy = x; break;
        default: sx = x; sy = y; break;
        }
    };
    memset(canvas, 16, cameraPixels);
    memset(canvas + cameraPixels, 128, cameraPixels / 2);
    memset(preview, 0, cameraPixels * 4);
    unsigned columns[cameraWidth];
    for (unsigned x = 0; x < scaledW; ++x)
        columns[x] = x * rw / scaledW;
    for (unsigned y = 0; y < scaledH; ++y) {
        unsigned row = (y + offsetY) * cameraWidth + offsetX;
        unsigned yy = y * rh / scaledH;
        for (unsigned x = 0; x < scaledW; ++x) {
            unsigned sx, sy;
            locate(columns[x], yy, sx, sy);
            const BYTE* uv = chroma + (sy / 2) * pitch + (sx & ~1u);
            int luma = source[sy * pitch + sx], u = uv[0] - 128, v = uv[1] - 128;
            int c = full ? 256 * luma : 298 * (luma - 16);
            int r = Clamp((c + (bt709 ? (full ? 403 : 459) : (full ? 359 : 409)) * v + 128) >> 8, 0, 255);
            int g = Clamp((c - (bt709 ? (full ? 48 : 55) : (full ? 88 : 100)) * u -
                (bt709 ? (full ? 120 : 136) : (full ? 183 : 208)) * v + 128) >> 8, 0, 255);
            int b = Clamp((c + (bt709 ? (full ? 475 : 541) : (full ? 454 : 516)) * u + 128) >> 8, 0, 255);
            unsigned pos = row + x;
            preview[4 * pos] = static_cast<BYTE>(b);
            preview[4 * pos + 1] = static_cast<BYTE>(g);
            preview[4 * pos + 2] = static_cast<BYTE>(r);
            canvas[pos] = static_cast<BYTE>(Clamp(16 + ((47 * r + 157 * g + 16 * b + 128) >> 8), 16, 235));
            // Average a 2-by-2 block of converted RGB for the output chroma sample.
            if ((x & y & 1) != 0) {
                auto p = preview + 4 * pos;
                auto top = p - 4 * cameraWidth;
                int rr = (r + p[-2] + top[2] + top[-2] + 2) / 4;
                int gg = (g + p[-3] + top[1] + top[-3] + 2) / 4;
                int bb = (b + p[-4] + top[0] + top[-4] + 2) / 4;
                auto out = canvas + cameraPixels + ((y + offsetY) / 2) * cameraWidth + offsetX + x - 1;
                out[0] = static_cast<BYTE>(Clamp(128 + ((-26 * rr - 87 * gg + 112 * bb + 128) >> 8), 16, 240));
                out[1] = static_cast<BYTE>(Clamp(128 + ((112 * rr - 102 * gg - 10 * bb + 128) >> 8), 16, 240));
            }
        }
    }
    if (camera) {
        BYTE* planes[]{canvas, canvas + cameraPixels};
        unsigned strides[]{cameraWidth, cameraWidth};
        video_queue_write(camera, planes, strides, GetTickCount64());
    }
}
