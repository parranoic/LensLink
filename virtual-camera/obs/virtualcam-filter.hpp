#pragma once
#include <windows.h>
#include <thread>
#include <vector>
#include <source/output-filter.hpp>
#include <source/dshow-formats.hpp>
#include <util/windows/WinHandle.hpp>
#include <util/threading-windows.h>
#include "shared-memory-queue.h"
#include "tiny-nv12-scale.h"

class VCamFilter final : public DShow::OutputFilter {
    WinHandle start;
    WinHandle stop;
    std::thread worker;
    volatile bool active = false;
    void Deliver();
    const wchar_t* FilterName() const override { return L"LensLink Camera"; }
public:
    VCamFilter();
    ~VCamFilter() override;
    STDMETHODIMP Pause() override;
    STDMETHODIMP Run(REFERENCE_TIME when) override;
    STDMETHODIMP Stop() override;
};
