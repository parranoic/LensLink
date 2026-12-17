#include <windows.h>
#include <algorithm>
#include "disconnected.hpp"

constexpr unsigned sourceWidth = 1920;
constexpr unsigned sourceHeight = 1080;

static std::vector<uint8_t> MakeDisconnected() {
    constexpr int width = sourceWidth, height = sourceHeight;
    std::vector<uint8_t> frame(width * height * 3 / 2, 128);
    std::fill_n(frame.begin(), width * height, 16);
    BITMAPINFO info{};
    info.bmiHeader = {sizeof(BITMAPINFOHEADER), width, -height, 1, 32, BI_RGB};
    void* bits = nullptr;
    HDC dc = CreateCompatibleDC(nullptr);
    HBITMAP image = CreateDIBSection(dc, &info, DIB_RGB_COLORS, &bits, nullptr, 0);
    if (dc && image && bits) {
        auto previous = SelectObject(dc, image);
        PatBlt(dc, 0, 0, width, height, BLACKNESS);
        SetTextColor(dc, RGB(110, 110, 110));
        SetBkMode(dc, TRANSPARENT);
        HFONT font = CreateFontW(-38, 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE,
            DEFAULT_CHARSET, 0, 0, ANTIALIASED_QUALITY, 0, L"Segoe UI");
        auto previousFont = SelectObject(dc, font);
        RECT rect{0, 0, width, height};
        DrawTextW(dc, L"LensLink disconnected", -1, &rect, DT_CENTER | DT_VCENTER | DT_SINGLELINE);
        GdiFlush();
        auto pixels = static_cast<uint32_t*>(bits);
        for (int i = 0; i < width * height; ++i)
            frame[i] = static_cast<uint8_t>(16 + (pixels[i] & 255) * 219 / 255);
        SelectObject(dc, previousFont);
        SelectObject(dc, previous);
        DeleteObject(font);
    }
    if (image) DeleteObject(image);
    if (dc) DeleteDC(dc);
    return frame;
}


const std::vector<uint8_t>& DisconnectedFrame() {
    static const auto frame = MakeDisconnected();
    return frame;
}
