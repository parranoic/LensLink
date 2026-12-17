// Media Foundation frame server source. Source lifecycle follows Microsoft's Windows-Camera sample.
#include <windows.h>
#include <wrl.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mferror.h>
#include <ks.h>
#include <ksmedia.h>
#include <ksproxy.h>
#include <propvarutil.h>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <mutex>
#include <deque>
#include <thread>
#include "shared-memory-queue.h"
#include "tiny-nv12-scale.h"
#include "disconnected.hpp"
#include "mf-camera-id.hpp"

using namespace Microsoft::WRL;
#define CHECK(call) do { HRESULT result = (call); if (FAILED(result)) return result; } while (false)
constexpr LONGLONG period = 333333;
constexpr unsigned streamId = 0;
constexpr unsigned baseWidth = 1920, baseHeight = 1080;

#define EVENTS() \
    STDMETHODIMP GetEvent(DWORD flags, IMFMediaEvent** value) override { return events->GetEvent(flags, value); } \
    STDMETHODIMP BeginGetEvent(IMFAsyncCallback* callback, IUnknown* state) override { return events->BeginGetEvent(callback, state); } \
    STDMETHODIMP EndGetEvent(IMFAsyncResult* result, IMFMediaEvent** value) override { return events->EndGetEvent(result, value); } \
    STDMETHODIMP QueueEvent(MediaEventType kind, REFGUID id, HRESULT hr, const PROPVARIANT* value) override { \
        return events->QueueEventParamVar(kind, id, hr, value); }

class Stream final : public RuntimeClass<RuntimeClassFlags<ClassicCom>,
    ChainInterfaces<IMFMediaStream2, IMFMediaStream, IMFMediaEventGenerator>, FtmBase> {
    ComPtr<IMFMediaEventQueue> events;
    ComPtr<IMFStreamDescriptor> descriptor;
    ComPtr<IMFAttributes> attributes;
    ComPtr<IMFMediaSource> source;
    std::mutex gate;
    std::condition_variable changed;
    std::deque<ComPtr<IUnknown>> requests;
    std::thread worker;
    bool shutdown = false;
    bool running = false;
    unsigned width = baseWidth, height = baseHeight;
    GUID format = MFVideoFormat_NV12;

public:
    HRESULT RuntimeClassInitialize(IMFMediaSource* parent) {
        source = parent;
        CHECK(MFCreateEventQueue(&events));
        CHECK(MFCreateAttributes(&attributes, 4));
        CHECK(attributes->SetGUID(MF_DEVICESTREAM_STREAM_CATEGORY, PINNAME_VIDEO_CAPTURE));
        CHECK(attributes->SetUINT32(MF_DEVICESTREAM_STREAM_ID, streamId));
        CHECK(attributes->SetUINT32(MF_DEVICESTREAM_FRAMESERVER_SHARED, 1));
        CHECK(attributes->SetUINT32(MF_DEVICESTREAM_ATTRIBUTE_FRAMESOURCE_TYPES, MFFrameSourceTypes_Color));
        constexpr unsigned sizes[][2]{{1920,1080}, {1280,720}, {640,360}};
        ComPtr<IMFMediaType> types[6];
        IMFMediaType* array[6]{};
        unsigned next = 0;
        for (const GUID& subtype : {MFVideoFormat_NV12, MFVideoFormat_YUY2}) {
            for (const auto& size : sizes) {
                auto& type = types[next];
                CHECK(MFCreateMediaType(&type));
                CHECK(type->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video));
                CHECK(type->SetGUID(MF_MT_SUBTYPE, subtype));
                CHECK(type->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive));
                CHECK(type->SetUINT32(MF_MT_ALL_SAMPLES_INDEPENDENT, TRUE));
                CHECK(type->SetUINT32(MF_MT_FIXED_SIZE_SAMPLES, TRUE));
                CHECK(type->SetUINT32(MF_MT_YUV_MATRIX, MFVideoTransferMatrix_BT709));
                CHECK(type->SetUINT32(MF_MT_VIDEO_NOMINAL_RANGE, MFNominalRange_16_235));
                CHECK(MFSetAttributeSize(type.Get(), MF_MT_FRAME_SIZE, size[0], size[1]));
                CHECK(MFSetAttributeRatio(type.Get(), MF_MT_FRAME_RATE, 30, 1));
                CHECK(MFSetAttributeRatio(type.Get(), MF_MT_PIXEL_ASPECT_RATIO, 1, 1));
                DWORD stride = size[0] * (subtype == MFVideoFormat_YUY2 ? 2 : 1);
                DWORD bytes = subtype == MFVideoFormat_YUY2 ? stride * size[1] : stride * size[1] * 3 / 2;
                CHECK(type->SetUINT32(MF_MT_DEFAULT_STRIDE, stride));
                CHECK(type->SetUINT32(MF_MT_SAMPLE_SIZE, bytes));
                CHECK(type->SetUINT32(MF_MT_AVG_BITRATE, bytes * 8 * 30));
                array[next++] = type.Get();
            }
        }
        CHECK(MFCreateStreamDescriptor(streamId, next, array, &descriptor));
        CHECK(attributes->CopyAllItems(descriptor.Get()));
        ComPtr<IMFMediaTypeHandler> handler;
        CHECK(descriptor->GetMediaTypeHandler(&handler));
        CHECK(handler->SetCurrentMediaType(array[0]));
        try { worker = std::thread([this] { Deliver(); }); }
        catch (...) { return E_OUTOFMEMORY; }
        return S_OK;
    }

    ~Stream() { Close(); }
    EVENTS()

    STDMETHODIMP GetMediaSource(IMFMediaSource** parent) override {
        std::lock_guard guard(gate);
        if (!parent) return E_POINTER;
        return shutdown ? MF_E_SHUTDOWN : source.CopyTo(parent);
    }

    STDMETHODIMP GetStreamDescriptor(IMFStreamDescriptor** value) override {
        return value ? descriptor.CopyTo(value) : E_POINTER;
    }

    HRESULT GetAttributes(IMFAttributes** value) {
        return value ? attributes.CopyTo(value) : E_POINTER;
    }

    STDMETHODIMP RequestSample(IUnknown* token) override {
        std::lock_guard guard(gate);
        if (shutdown) return MF_E_SHUTDOWN;
        if (!running) return MF_E_INVALIDREQUEST;
        if (requests.size() >= 12) return MF_E_NOTACCEPTING;
        try { requests.emplace_back(token); }
        catch (...) { return E_OUTOFMEMORY; }
        changed.notify_one();
        return S_OK;
    }

    STDMETHODIMP SetStreamState(MF_STREAM_STATE state) override {
        if (state == MF_STREAM_STATE_RUNNING) return S_OK;
        if (state == MF_STREAM_STATE_STOPPED) return Halt();
        return MF_E_INVALID_STATE_TRANSITION;
    }

    STDMETHODIMP GetStreamState(MF_STREAM_STATE* state) override {
        if (!state) return E_POINTER;
        std::lock_guard guard(gate);
        *state = running ? MF_STREAM_STATE_RUNNING : MF_STREAM_STATE_STOPPED;
        return shutdown ? MF_E_SHUTDOWN : S_OK;
    }

    HRESULT Configure(IMFMediaType* type) {
        std::lock_guard guard(gate);
        if (shutdown) return MF_E_SHUTDOWN;
        unsigned w = 0, h = 0;
        GUID subtype{};
        CHECK(MFGetAttributeSize(type, MF_MT_FRAME_SIZE, &w, &h));
        CHECK(type->GetGUID(MF_MT_SUBTYPE, &subtype));
        if (!((w == 1920 && h == 1080) || (w == 1280 && h == 720) || (w == 640 && h == 360)) ||
            (subtype != MFVideoFormat_NV12 && subtype != MFVideoFormat_YUY2)) return MF_E_INVALIDMEDIATYPE;
        width = w;
        height = h;
        format = subtype;
        return S_OK;
    }

    HRESULT Begin(const PROPVARIANT* position) {
        std::lock_guard guard(gate);
        if (shutdown) return MF_E_SHUTDOWN;
        running = true;
        changed.notify_all();
        return events->QueueEventParamVar(MEStreamStarted, GUID_NULL, S_OK, position);
    }

    HRESULT Halt() {
        std::lock_guard guard(gate);
        if (shutdown) return MF_E_SHUTDOWN;
        if (!running) return S_OK;
        running = false;
        requests.clear();
        changed.notify_all();
        return events->QueueEventParamVar(MEStreamStopped, GUID_NULL, S_OK, nullptr);
    }

    void Close() {
        {
            std::lock_guard guard(gate);
            if (shutdown) return;
            shutdown = true;
            running = false;
            requests.clear();
            source.Reset();
            changed.notify_all();
        }
        if (worker.joinable()) worker.join();
        if (events) events->Shutdown();
    }

private:
    void Deliver() {
        HRESULT co = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        video_queue_t* queue = nullptr;
        auto next = std::chrono::steady_clock::now();
        std::unique_lock lock(gate);
        while (!shutdown) {
            changed.wait(lock, [&] { return shutdown || (running && !requests.empty()); });
            if (shutdown) break;
            auto now = std::chrono::steady_clock::now();
            if (next > now) {
                changed.wait_until(lock, next, [&] { return shutdown || !running; });
                if (shutdown || !running) continue;
            }
            next = (std::max)(next + std::chrono::microseconds(33333), now);
            auto token = std::move(requests.front());
            requests.pop_front();
            HRESULT hr = Sample(queue, width, height, format == MFVideoFormat_YUY2, token.Get());
            if (FAILED(hr)) events->QueueEventParamVar(MEError, GUID_NULL, hr, nullptr);
        }
        lock.unlock();
        video_queue_close(queue);
        if (SUCCEEDED(co)) CoUninitialize();
    }

    HRESULT Sample(video_queue_t*& queue, unsigned w, unsigned h, bool yuy2, IUnknown* token) {
        if (!queue) queue = video_queue_open();
        auto state = video_queue_state(queue);
        if (state == SHARED_QUEUE_STATE_STOPPING) {
            video_queue_close(queue);
            queue = nullptr;
        }
        ComPtr<IMFSample> sample;
        ComPtr<IMFMediaBuffer> buffer;
        unsigned length = yuy2 ? w * h * 2 : w * h * 3 / 2;
        CHECK(MFCreateSample(&sample));
        CHECK(MFCreateMemoryBuffer(length, &buffer));
        BYTE* pixels = nullptr;
        CHECK(buffer->Lock(&pixels, nullptr, nullptr));
        nv12_scale_t scale{};
        nv12_scale_init(&scale, yuy2 ? TARGET_FORMAT_YUY2 : TARGET_FORMAT_NV12, w, h, baseWidth, baseHeight);
        uint64_t stamp = 0;
        if (state != SHARED_QUEUE_STATE_READY || !video_queue_read(queue, &scale, pixels, &stamp)) {
            nv12_do_scale(&scale, pixels, DisconnectedFrame().data());
            if (state == SHARED_QUEUE_STATE_READY) {
                video_queue_close(queue);
                queue = nullptr;
            }
        }
        CHECK(buffer->Unlock());
        CHECK(buffer->SetCurrentLength(length));
        CHECK(sample->AddBuffer(buffer.Get()));
        CHECK(sample->SetSampleTime(MFGetSystemTime()));
        CHECK(sample->SetSampleDuration(period));
        CHECK(sample->SetUINT32(MFSampleExtension_CleanPoint, TRUE));
        if (token) CHECK(sample->SetUnknown(MFSampleExtension_Token, token));
        return events->QueueEventParamUnk(MEMediaSample, GUID_NULL, S_OK, sample.Get());
    }
};

class Source final : public RuntimeClass<RuntimeClassFlags<ClassicCom>,
    ChainInterfaces<IMFMediaSourceEx, IMFMediaSource, IMFMediaEventGenerator>,
    IMFGetService, IKsControl, IMFSampleAllocatorControl, FtmBase> {
    ComPtr<IMFMediaEventQueue> events;
    ComPtr<IMFAttributes> attributes;
    ComPtr<IMFPresentationDescriptor> presentation;
    ComPtr<Stream> stream;
    std::mutex gate;
    bool shutdown = false;
    bool started = false;

public:
    HRESULT RuntimeClassInitialize(IMFAttributes* value) {
        CHECK(MFCreateEventQueue(&events));
        CHECK(MFCreateAttributes(&attributes, 8));
        if (value) CHECK(value->CopyAllItems(attributes.Get()));
        CHECK(attributes->SetGUID(MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE, MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_GUID));
        ComPtr<IMFSensorProfileCollection> profiles;
        ComPtr<IMFSensorProfile> profile;
        if (SUCCEEDED(MFCreateSensorProfileCollection(&profiles)) &&
            SUCCEEDED(MFCreateSensorProfile(KSCAMERAPROFILE_Legacy, 0, nullptr, &profile)) &&
            SUCCEEDED(profile->AddProfileFilter(streamId, L"((RES==;FRT<=30,1;SUT==))")) &&
            SUCCEEDED(profiles->AddProfile(profile.Get())))
            attributes->SetUnknown(MF_DEVICEMFT_SENSORPROFILE_COLLECTION, profiles.Get());

        CHECK(MakeAndInitialize<Stream>(&stream, static_cast<IMFMediaSource*>(this)));
        ComPtr<IMFStreamDescriptor> desc;
        HRESULT hr = stream->GetStreamDescriptor(&desc);
        if (SUCCEEDED(hr)) {
            IMFStreamDescriptor* descriptors[]{desc.Get()};
            hr = MFCreatePresentationDescriptor(1, descriptors, &presentation);
            if (SUCCEEDED(hr)) hr = presentation->SelectStream(0);
        }
        if (FAILED(hr)) stream->Close();
        return hr;
    }

    EVENTS()
    STDMETHODIMP GetCharacteristics(DWORD* value) override {
        if (!value) return E_POINTER;
        *value = MFMEDIASOURCE_IS_LIVE;
        return S_OK;
    }
    STDMETHODIMP CreatePresentationDescriptor(IMFPresentationDescriptor** value) override {
        std::lock_guard guard(gate);
        return shutdown ? MF_E_SHUTDOWN : presentation->Clone(value);
    }
    STDMETHODIMP Start(IMFPresentationDescriptor* selection, const GUID* timeFormat, const PROPVARIANT* position) override {
        if (!selection || !position) return E_POINTER;
        if (timeFormat && *timeFormat != GUID_NULL) return MF_E_UNSUPPORTED_TIME_FORMAT;
        std::lock_guard guard(gate);
        if (shutdown) return MF_E_SHUTDOWN;
        BOOL enabled = FALSE;
        ComPtr<IMFStreamDescriptor> desc;
        ComPtr<IMFMediaTypeHandler> handler;
        ComPtr<IMFMediaType> type;
        DWORD id = 0;
        CHECK(selection->GetStreamDescriptorByIndex(0, &enabled, &desc));
        CHECK(desc->GetStreamIdentifier(&id));
        if (!enabled || id != streamId) return MF_E_INVALIDREQUEST;
        CHECK(desc->GetMediaTypeHandler(&handler));
        CHECK(handler->GetCurrentMediaType(&type));
        CHECK(stream->Configure(type.Get()));
        CHECK(events->QueueEventParamUnk(started ? MEUpdatedStream : MENewStream, GUID_NULL, S_OK,
            static_cast<IMFMediaStream*>(stream.Get())));
        CHECK(stream->Begin(position));
        CHECK(events->QueueEventParamVar(MESourceStarted, GUID_NULL, S_OK, position));
        started = true;
        return S_OK;
    }
    STDMETHODIMP Stop() override {
        std::lock_guard guard(gate);
        if (shutdown) return MF_E_SHUTDOWN;
        CHECK(stream->Halt());
        return events->QueueEventParamVar(MESourceStopped, GUID_NULL, S_OK, nullptr);
    }
    STDMETHODIMP Pause() override { return MF_E_INVALID_STATE_TRANSITION; }
    STDMETHODIMP Shutdown() override {
        std::lock_guard guard(gate);
        if (shutdown) return MF_E_SHUTDOWN;
        shutdown = true;
        stream->Close();
        stream.Reset();
        return events->Shutdown();
    }
    STDMETHODIMP GetSourceAttributes(IMFAttributes** value) override {
        if (!value) return E_POINTER;
        return attributes.CopyTo(value);
    }
    STDMETHODIMP GetStreamAttributes(DWORD id, IMFAttributes** value) override {
        std::lock_guard guard(gate);
        if (shutdown) return MF_E_SHUTDOWN;
        return id == streamId ? stream->GetAttributes(value) : MF_E_INVALIDSTREAMNUMBER;
    }
    STDMETHODIMP SetD3DManager(IUnknown*) override { return S_OK; }
    STDMETHODIMP GetService(REFGUID, REFIID, void** value) override {
        if (value) *value = nullptr;
        return MF_E_UNSUPPORTED_SERVICE;
    }
    STDMETHODIMP KsProperty(PKSPROPERTY, ULONG, void*, ULONG, ULONG* written) override {
        if (written) *written = 0;
        return HRESULT_FROM_WIN32(ERROR_SET_NOT_FOUND);
    }
    STDMETHODIMP KsMethod(PKSMETHOD, ULONG, void*, ULONG, ULONG*) override { return E_NOTIMPL; }
    STDMETHODIMP KsEvent(PKSEVENT, ULONG, void*, ULONG, ULONG*) override { return E_NOTIMPL; }
    STDMETHODIMP SetDefaultAllocator(DWORD, IUnknown*) override { return S_OK; }
    STDMETHODIMP GetAllocatorUsage(DWORD id, DWORD* input, MFSampleAllocatorUsage* usage) override {
        if (!usage || !input) return E_POINTER;
        if (id != streamId) return MF_E_INVALIDSTREAMNUMBER;
        *input = streamId;
        *usage = MFSampleAllocatorUsage_UsesCustomAllocator;
        return S_OK;
    }
};

class Activate final : public RuntimeClass<RuntimeClassFlags<ClassicCom>,
    ChainInterfaces<IMFActivate, IMFAttributes>, FtmBase> {
    ComPtr<IMFAttributes> attributes;
    ComPtr<Source> source;
    std::mutex gate;
public:
    HRESULT RuntimeClassInitialize() { return MFCreateAttributes(&attributes, 8); }
    STDMETHODIMP ActivateObject(REFIID id, void** object) override {
        std::lock_guard guard(gate);
        if (!source) CHECK(MakeAndInitialize<Source>(&source, attributes.Get()));
        return source.CopyTo(id, object);
    }
    STDMETHODIMP ShutdownObject() override {
        std::lock_guard guard(gate);
        if (source) source->Shutdown();
        source.Reset();
        return S_OK;
    }
    STDMETHODIMP DetachObject() override {
        std::lock_guard guard(gate);
        source.Reset();
        return S_OK;
    }
#define ATTR(name, signature, args) STDMETHODIMP name signature override { return attributes->name args; }
    ATTR(GetItem, (REFGUID k, PROPVARIANT* v), (k, v))
    ATTR(GetItemType, (REFGUID k, MF_ATTRIBUTE_TYPE* v), (k, v))
    ATTR(CompareItem, (REFGUID k, REFPROPVARIANT v, BOOL* r), (k, v, r))
    ATTR(Compare, (IMFAttributes* a, MF_ATTRIBUTES_MATCH_TYPE k, BOOL* v), (a, k, v))
    ATTR(GetUINT32, (REFGUID k, UINT32* v), (k, v))
    ATTR(GetUINT64, (REFGUID k, UINT64* v), (k, v))
    ATTR(GetDouble, (REFGUID k, double* v), (k, v))
    ATTR(GetGUID, (REFGUID k, GUID* v), (k, v))
    ATTR(GetStringLength, (REFGUID k, UINT32* v), (k, v))
    ATTR(GetString, (REFGUID k, LPWSTR v, UINT32 n, UINT32* r), (k, v, n, r))
    ATTR(GetAllocatedString, (REFGUID k, LPWSTR* v, UINT32* r), (k, v, r))
    ATTR(GetBlobSize, (REFGUID k, UINT32* v), (k, v))
    ATTR(GetBlob, (REFGUID k, UINT8* v, UINT32 n, UINT32* r), (k, v, n, r))
    ATTR(GetAllocatedBlob, (REFGUID k, UINT8** v, UINT32* r), (k, v, r))
    ATTR(GetUnknown, (REFGUID k, REFIID iid, LPVOID* v), (k, iid, v))
    ATTR(SetItem, (REFGUID k, REFPROPVARIANT v), (k, v))
    ATTR(DeleteItem, (REFGUID k), (k))
    ATTR(DeleteAllItems, (), ())
    ATTR(SetUINT32, (REFGUID k, UINT32 v), (k, v))
    ATTR(SetUINT64, (REFGUID k, UINT64 v), (k, v))
    ATTR(SetDouble, (REFGUID k, double v), (k, v))
    ATTR(SetGUID, (REFGUID k, REFGUID v), (k, v))
    ATTR(SetString, (REFGUID k, LPCWSTR v), (k, v))
    ATTR(SetBlob, (REFGUID k, const UINT8* v, UINT32 n), (k, v, n))
    ATTR(SetUnknown, (REFGUID k, IUnknown* v), (k, v))
    ATTR(LockStore, (), ())
    ATTR(UnlockStore, (), ())
    ATTR(GetCount, (UINT32* v), (v))
    ATTR(GetItemByIndex, (UINT32 i, GUID* k, PROPVARIANT* v), (i, k, v))
    ATTR(CopyAllItems, (IMFAttributes* v), (v))
#undef ATTR
};

class Factory final : public RuntimeClass<RuntimeClassFlags<ClassicCom>, IClassFactory> {
public:
    STDMETHODIMP CreateInstance(IUnknown* outer, REFIID id, void** object) override {
        if (outer) return CLASS_E_NOAGGREGATION;
        ComPtr<Activate> activate;
        CHECK(MakeAndInitialize<Activate>(&activate));
        return activate.CopyTo(id, object);
    }
    STDMETHODIMP LockServer(BOOL) override { return S_OK; }
};

STDAPI DllCanUnloadNow() { return S_FALSE; }

STDAPI DllGetClassObject(REFCLSID cls, REFIID id, void** object) {
    if (!object) return E_POINTER;
    *object = nullptr;
    GUID expected{};
    CLSIDFromString(LL_MF_SOURCE_ID, &expected);
    if (expected != cls) return CLASS_E_CLASSNOTAVAILABLE;
    auto factory = Make<Factory>();
    return factory ? factory.CopyTo(id, object) : E_OUTOFMEMORY;
}

