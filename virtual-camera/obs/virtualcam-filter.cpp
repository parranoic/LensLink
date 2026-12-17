// Adapted from the OBS Studio virtual camera filter. See COPYING.
#include "virtualcam-filter.hpp"
#include "sleepto.h"
#include "../disconnected.hpp"
#include <algorithm>

using namespace DShow;
extern volatile long locks;
constexpr long long frameInterval = 333333;
constexpr unsigned sourceWidth = 1920;
constexpr unsigned sourceHeight = 1080;

VCamFilter::VCamFilter() : OutputFilter(VideoFormat::NV12, sourceWidth, sourceHeight, frameInterval),
    start(CreateEventW(nullptr, TRUE, FALSE, nullptr)),
    stop(CreateEventW(nullptr, TRUE, FALSE, nullptr))
{
    for (auto format : {VideoFormat::NV12, VideoFormat::YUY2, VideoFormat::I420}) {
        if (format != VideoFormat::NV12)
            AddVideoFormat(format, sourceWidth, sourceHeight, frameInterval);
        AddVideoFormat(format, 1280, 720, frameInterval);
        AddVideoFormat(format, 640, 360, frameInterval);
        AddVideoFormat(format, 640, 480, frameInterval);
    }
    worker = std::thread([this] { Deliver(); });
    os_atomic_inc_long(&locks);
}

VCamFilter::~VCamFilter() {
    SetEvent(stop);
    worker.join();
    os_atomic_dec_long(&locks);
}

STDMETHODIMP VCamFilter::Pause() {
    auto result = OutputFilter::Pause();
    if (SUCCEEDED(result)) {
        os_atomic_set_bool(&active, true);
        SetEvent(start);
    }
    return result;
}

STDMETHODIMP VCamFilter::Run(REFERENCE_TIME when) {
    auto result = OutputFilter::Run(when);
    if (SUCCEEDED(result)) {
        os_atomic_set_bool(&active, true);
        SetEvent(start);
    }
    return result;
}

STDMETHODIMP VCamFilter::Stop() {
    os_atomic_set_bool(&active, false);
    return OutputFilter::Stop();
}

void VCamFilter::Deliver() {
    HANDLE events[]{stop, start};
    if (WaitForMultipleObjects(2, events, FALSE, INFINITE) != WAIT_OBJECT_0 + 1)
        return;

    const auto& disconnected = DisconnectedFrame();
    video_queue_t* queue = nullptr;
    uint64_t next = gettime_100ns();
    while (WaitForSingleObject(stop, 0) == WAIT_TIMEOUT) {
        if (os_atomic_load_bool(&active)) {
            if (!queue) queue = video_queue_open();
            auto state = video_queue_state(queue);
            if (state == SHARED_QUEUE_STATE_STOPPING) {
                video_queue_close(queue);
                queue = nullptr;
            }
            uint8_t* sample = nullptr;
            if (LockSampleData(&sample)) {
                auto format = GetVideoFormat();
                auto target = format == VideoFormat::YUY2 ? TARGET_FORMAT_YUY2 :
                    format == VideoFormat::I420 ? TARGET_FORMAT_I420 : TARGET_FORMAT_NV12;
                nv12_scale_t scale{};
                nv12_scale_init(&scale, target, GetCX(), GetCY(), sourceWidth, sourceHeight);
                uint64_t written = 0;
                if (state != SHARED_QUEUE_STATE_READY || !video_queue_read(queue, &scale, sample, &written)) {
                    nv12_do_scale(&scale, sample, disconnected.data());
                    if (state == SHARED_QUEUE_STATE_READY) {
                        video_queue_close(queue);
                        queue = nullptr;
                    }
                }
                REFERENCE_TIME timestamp = static_cast<REFERENCE_TIME>(next);
                if (clock) clock->GetTime(&timestamp);
                UnlockSampleData(timestamp, timestamp + frameInterval);
            }
        }
        next = std::max(next + frameInterval, gettime_100ns());
        sleepto_100ns(next);
    }
    video_queue_close(queue);
}

