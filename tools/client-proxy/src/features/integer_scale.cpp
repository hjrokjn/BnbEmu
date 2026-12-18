#include "integer_scale.h"
#include "../log.h"

#include <windowsx.h>
#include <algorithm>

namespace {

using SetProcessDpiAwarenessContextFn = BOOL(WINAPI*)(void* value);
using SetProcessDPIAwareFn = BOOL(WINAPI*)();
using GetDpiForWindowFn = UINT(WINAPI*)(HWND hwnd);
using AdjustWindowRectExForDpiFn = BOOL(WINAPI*)(LPRECT lpRect, DWORD dwStyle, BOOL bMenu, DWORD dwExStyle, UINT dpi);

constexpr UINT kWmDpiChanged = 0x02E0;

bool IsClientSpaceMouseMessage(UINT msg) {
    // WM_MOUSEWHEEL (0x020A) and WM_MOUSEHWHEEL (0x020E) carry screen coordinates,
    // so they must NOT be divided as client coordinates.
    return (msg >= WM_MOUSEMOVE && msg <= WM_MBUTTONDBLCLK) ||
           (msg >= WM_XBUTTONDOWN && msg <= WM_XBUTTONDBLCLK);
}

}  // namespace

IntegerScaleFeature::IntegerScaleFeature(int scale, bool dpiAware, bool centerWindow)
    : scale_(std::max(1, scale)), dpiAware_(dpiAware), centerWindow_(centerWindow) {}

IntegerScaleFeature::~IntegerScaleFeature() {
    ReleaseOffscreenTarget();
}

void IntegerScaleFeature::OnAttach() {
    if (dpiAware_ && scale_ > 1) {
        EnableDpiAwareness();
    }
}

void IntegerScaleFeature::OnDetach() {
    ReleaseOffscreenTarget();
    scalingActive_ = false;
    pendingScale_ = false;
    activeHwnd_ = nullptr;
}

void IntegerScaleFeature::EnableDpiAwareness() {
    HMODULE user32 = GetModuleHandleW(L"user32.dll");
    if (!user32) {
        return;
    }

    // DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 == (DPI_AWARENESS_CONTEXT)-4
    auto setCtx = reinterpret_cast<SetProcessDpiAwarenessContextFn>(
        GetProcAddress(user32, "SetProcessDpiAwarenessContext"));
    if (setCtx && setCtx(reinterpret_cast<void*>(-4))) {
        logger::Write("IntegerScale: enabled Per-Monitor V2 DPI awareness");
        return;
    }

    auto setLegacy = reinterpret_cast<SetProcessDPIAwareFn>(
        GetProcAddress(user32, "SetProcessDPIAware"));
    if (setLegacy && setLegacy()) {
        logger::Write("IntegerScale: enabled legacy system DPI awareness");
    }
}

void IntegerScaleFeature::PreparePresentParams(const D3DPRESENT_PARAMETERS& origPP,
                                               D3DPRESENT_PARAMETERS& modPP) {
    pendingScale_ = false;
    if (!origPP.Windowed || scale_ <= 1) {
        logger::Write("IntegerScale: bypass (Windowed=%d, Scale=%d)", origPP.Windowed ? 1 : 0, scale_);
        return;
    }

    UINT w = origPP.BackBufferWidth ? origPP.BackBufferWidth : 800;
    UINT h = origPP.BackBufferHeight ? origPP.BackBufferHeight : 600;
    logicalWidth_ = w;
    logicalHeight_ = h;

    modPP.BackBufferWidth = w * static_cast<UINT>(scale_);
    modPP.BackBufferHeight = h * static_cast<UINT>(scale_);
    // Avoid DWM lockable-backbuffer slow path / StretchRect restriction on the physical
    // display surface; GetBackBuffer(0, 0) redirects to the lockable 800x600 offscreen RT.
    modPP.Flags &= ~D3DPRESENTFLAG_LOCKABLE_BACKBUFFER;
    pendingScale_ = true;

    logger::Write("IntegerScale: requesting %ux%u physical backbuffer for %ux%u logical (%dx)",
                  modPP.BackBufferWidth,
                  modPP.BackBufferHeight,
                  logicalWidth_,
                  logicalHeight_,
                  scale_);
}

bool IntegerScaleFeature::CreateOffscreenTarget(IDirect3DDevice9* realDevice,
                                                const D3DPRESENT_PARAMETERS& origPP) {
    ReleaseOffscreenTarget();
    stretchWarned_ = false;

    IDirect3DSurface9* backBuf = nullptr;
    HRESULT hr = realDevice->GetBackBuffer(0, 0, D3DBACKBUFFER_TYPE_MONO, &backBuf);
    if (FAILED(hr) || !backBuf) {
        logger::Write("IntegerScale: GetBackBuffer failed: 0x%08lX", static_cast<unsigned long>(hr));
        return false;
    }

    D3DSURFACE_DESC desc{};
    hr = backBuf->GetDesc(&desc);
    if (FAILED(hr)) {
        logger::Write("IntegerScale: GetDesc failed: 0x%08lX", static_cast<unsigned long>(hr));
        backBuf->Release();
        return false;
    }

    bool wantLockable = ((origPP.Flags & D3DPRESENTFLAG_LOCKABLE_BACKBUFFER) != 0) &&
                        (desc.MultiSampleType == D3DMULTISAMPLE_NONE);

    auto tryCreate = [&](BOOL lockable) -> IDirect3DSurface9* {
        IDirect3DSurface9* rt = nullptr;
        HRESULT cHr = realDevice->CreateRenderTarget(
            logicalWidth_,
            logicalHeight_,
            desc.Format,
            desc.MultiSampleType,
            desc.MultiSampleQuality,
            lockable,
            &rt,
            nullptr);
        if (FAILED(cHr) || !rt) {
            logger::Write("IntegerScale: CreateRenderTarget(lockable=%d) failed: 0x%08lX",
                          lockable ? 1 : 0,
                          static_cast<unsigned long>(cHr));
            return nullptr;
        }
        HRESULT sHr = realDevice->StretchRect(rt, nullptr, backBuf, nullptr, D3DTEXF_POINT);
        if (FAILED(sHr)) {
            logger::Write("IntegerScale: probe StretchRect(POINT, lockable=%d) failed: 0x%08lX",
                          lockable ? 1 : 0,
                          static_cast<unsigned long>(sHr));
            rt->Release();
            return nullptr;
        }
        return rt;
    };

    bool usedLockable = false;
    if (wantLockable) {
        offscreenRT_ = tryCreate(TRUE);
        usedLockable = (offscreenRT_ != nullptr);
    }
    if (!offscreenRT_) {
        offscreenRT_ = tryCreate(FALSE);
    }

    backBuf->Release();
    if (!offscreenRT_) {
        return false;
    }

    realDevice->ColorFill(offscreenRT_, nullptr, D3DCOLOR_XRGB(0, 0, 0));
    hr = realDevice->SetRenderTarget(0, offscreenRT_);
    if (FAILED(hr)) {
        logger::Write("IntegerScale: SetRenderTarget(0, offscreenRT) failed: 0x%08lX",
                      static_cast<unsigned long>(hr));
        ReleaseOffscreenTarget();
        return false;
    }

    logger::Write("IntegerScale: bound %ux%u offscreen RT (format=%u, lockable=%d)",
                  logicalWidth_,
                  logicalHeight_,
                  static_cast<unsigned>(desc.Format),
                  usedLockable ? 1 : 0);
    return true;
}

void IntegerScaleFeature::ReleaseOffscreenTarget() {
    if (offscreenRT_) {
        offscreenRT_->Release();
        offscreenRT_ = nullptr;
    }
}

void IntegerScaleFeature::OnCreateDeviceBefore(HWND /*targetHwnd*/,
                                               const D3DPRESENT_PARAMETERS& origPP,
                                               D3DPRESENT_PARAMETERS& modPP) {
    scalingActive_ = false;
    PreparePresentParams(origPP, modPP);
}

void IntegerScaleFeature::OnCreateDeviceAfter(IDirect3DDevice9* realDevice,
                                              HWND targetHwnd,
                                              const D3DPRESENT_PARAMETERS& origPP,
                                              const D3DPRESENT_PARAMETERS& /*modPP*/,
                                              HRESULT hr) {
    activeHwnd_ = targetHwnd;
    if (FAILED(hr) || !realDevice || !pendingScale_) {
        scalingActive_ = false;
        return;
    }

    if (CreateOffscreenTarget(realDevice, origPP)) {
        scalingActive_ = true;
        ApplyWindowSize(targetHwnd, centerWindow_);
        SyncInitialCursor(targetHwnd);
    } else {
        scalingActive_ = false;
    }
}

void IntegerScaleFeature::OnDeviceDestroy(IDirect3DDevice9* /*realDevice*/) {
    ReleaseOffscreenTarget();
    scalingActive_ = false;
    pendingScale_ = false;
    activeHwnd_ = nullptr;
}

void IntegerScaleFeature::OnResetBefore(IDirect3DDevice9* /*realDevice*/,
                                        const D3DPRESENT_PARAMETERS& origPP,
                                        D3DPRESENT_PARAMETERS& modPP) {
    ReleaseOffscreenTarget();
    scalingActive_ = false;
    PreparePresentParams(origPP, modPP);
}

void IntegerScaleFeature::OnResetAfter(IDirect3DDevice9* realDevice,
                                       HWND targetHwnd,
                                       const D3DPRESENT_PARAMETERS& origPP,
                                       const D3DPRESENT_PARAMETERS& /*modPP*/,
                                       HRESULT hr) {
    if (targetHwnd) {
        activeHwnd_ = targetHwnd;
    }
    if (FAILED(hr) || !realDevice || !pendingScale_) {
        scalingActive_ = false;
        return;
    }

    if (CreateOffscreenTarget(realDevice, origPP)) {
        scalingActive_ = true;
        ApplyWindowSize(activeHwnd_, centerWindow_);
        SyncInitialCursor(activeHwnd_);
    } else {
        scalingActive_ = false;
    }
}

void IntegerScaleFeature::OnPresentBefore(IDirect3DDevice9* realDevice,
                                          const RECT*& pSrcRect,
                                          const RECT*& pDstRect,
                                          HWND /*hDestWindowOverride*/,
                                          RECT& srcRectStorage,
                                          RECT& dstRectStorage) {
    if (!scalingActive_ || !offscreenRT_ || !realDevice) {
        return;
    }

    IDirect3DSurface9* backBuf = nullptr;
    HRESULT hr = realDevice->GetBackBuffer(0, 0, D3DBACKBUFFER_TYPE_MONO, &backBuf);
    if (FAILED(hr) || !backBuf) {
        return;
    }

    const RECT* stretchSrc = pSrcRect;
    const RECT* stretchDst = nullptr;
    if (pDstRect) {
        dstRectStorage.left = pDstRect->left * scale_;
        dstRectStorage.top = pDstRect->top * scale_;
        dstRectStorage.right = pDstRect->right * scale_;
        dstRectStorage.bottom = pDstRect->bottom * scale_;
        stretchDst = &dstRectStorage;
    }

    hr = realDevice->StretchRect(offscreenRT_, stretchSrc, backBuf, stretchDst, D3DTEXF_POINT);
    if (FAILED(hr)) {
        if (!stretchWarned_) {
            stretchWarned_ = true;
            logger::Write("IntegerScale: StretchRect(POINT) failed: 0x%08lX", static_cast<unsigned long>(hr));
        }
        realDevice->StretchRect(offscreenRT_, stretchSrc, backBuf, stretchDst, D3DTEXF_NONE);
    }
    backBuf->Release();

    if (pSrcRect) {
        srcRectStorage.left = pSrcRect->left * scale_;
        srcRectStorage.top = pSrcRect->top * scale_;
        srcRectStorage.right = pSrcRect->right * scale_;
        srcRectStorage.bottom = pSrcRect->bottom * scale_;
        pSrcRect = &srcRectStorage;
    }
    if (pDstRect) {
        pDstRect = &dstRectStorage;
    }
}

IDirect3DSurface9* IntegerScaleFeature::OverrideBackBuffer(IDirect3DDevice9* /*realDevice*/) {
    if (!scalingActive_ || !offscreenRT_) {
        return nullptr;
    }
    return offscreenRT_;
}

void IntegerScaleFeature::OnSetRenderTarget(IDirect3DDevice9* realDevice,
                                            DWORD rtIndex,
                                            IDirect3DSurface9*& pRenderTarget) {
    if (!scalingActive_ || !offscreenRT_ || rtIndex != 0 || !pRenderTarget || pRenderTarget == offscreenRT_) {
        return;
    }

    IDirect3DSurface9* backBuf = nullptr;
    if (SUCCEEDED(realDevice->GetBackBuffer(0, 0, D3DBACKBUFFER_TYPE_MONO, &backBuf)) && backBuf) {
        if (pRenderTarget == backBuf) {
            pRenderTarget = offscreenRT_;
        }
        backBuf->Release();
    }
}

void IntegerScaleFeature::ComputeOuterSize(HWND hwnd, int& outW, int& outH) const {
    RECT rc{0, 0, static_cast<LONG>(logicalWidth_) * scale_, static_cast<LONG>(logicalHeight_) * scale_};
    DWORD style = static_cast<DWORD>(GetWindowLongA(hwnd, GWL_STYLE));
    DWORD exStyle = static_cast<DWORD>(GetWindowLongA(hwnd, GWL_EXSTYLE));
    BOOL hasMenu = (GetMenu(hwnd) != nullptr) ? TRUE : FALSE;

    HMODULE user32 = GetModuleHandleW(L"user32.dll");
    auto getDpi = user32 ? reinterpret_cast<GetDpiForWindowFn>(GetProcAddress(user32, "GetDpiForWindow")) : nullptr;
    auto adjustForDpi = user32
                            ? reinterpret_cast<AdjustWindowRectExForDpiFn>(
                                  GetProcAddress(user32, "AdjustWindowRectExForDpi"))
                            : nullptr;

    if (getDpi && adjustForDpi) {
        UINT dpi = getDpi(hwnd);
        if (dpi > 0 && adjustForDpi(&rc, style, hasMenu, exStyle, dpi)) {
            outW = rc.right - rc.left;
            outH = rc.bottom - rc.top;
            return;
        }
    }

    AdjustWindowRectEx(&rc, style, hasMenu, exStyle);
    outW = rc.right - rc.left;
    outH = rc.bottom - rc.top;
}

void IntegerScaleFeature::ComputeCenteredOrigin(HWND hwnd, int outerW, int outerH, int& outX, int& outY) const {
    RECT work{};
    HMONITOR mon = MonitorFromWindow(hwnd, MONITOR_DEFAULTTOPRIMARY);
    MONITORINFO mi{};
    mi.cbSize = sizeof(mi);
    if (GetMonitorInfoW(mon, &mi)) {
        work = mi.rcWork;
    } else {
        SystemParametersInfoW(SPI_GETWORKAREA, 0, &work, 0);
    }

    int workW = work.right - work.left;
    int workH = work.bottom - work.top;
    outX = work.left + (workW - outerW) / 2;
    outY = work.top + (workH - outerH) / 2;

    // Keep the top-left corner reachable so the title bar never hides off-screen.
    if (outX < work.left) {
        outX = work.left;
    }
    if (outY < work.top) {
        outY = work.top;
    }
}

void IntegerScaleFeature::ApplyWindowSize(HWND hwnd, bool center) {
    if (!hwnd || !IsWindow(hwnd) || IsIconic(hwnd)) {
        return;
    }

    int outerW = 0;
    int outerH = 0;
    ComputeOuterSize(hwnd, outerW, outerH);

    int x = 0;
    int y = 0;
    UINT flags = SWP_NOZORDER | SWP_NOACTIVATE | SWP_FRAMECHANGED;
    if (center) {
        ComputeCenteredOrigin(hwnd, outerW, outerH, x, y);
    } else {
        flags |= SWP_NOMOVE;
    }

    resizingWindow_ = true;
    SetWindowPos(hwnd, nullptr, x, y, outerW, outerH, flags);
    resizingWindow_ = false;

    RECT client{};
    GetClientRect(hwnd, &client);
    logger::Write("IntegerScale: resized window outer=%dx%d client=%ldx%ld",
                  outerW,
                  outerH,
                  client.right - client.left,
                  client.bottom - client.top);
}

void IntegerScaleFeature::SyncInitialCursor(HWND hwnd) const {
    if (!hwnd || !IsWindow(hwnd)) {
        return;
    }
    POINT pt{};
    if (!GetCursorPos(&pt) || !ScreenToClient(hwnd, &pt)) {
        return;
    }
    RECT rc{};
    if (GetClientRect(hwnd, &rc) && PtInRect(&rc, pt)) {
        PostMessageA(hwnd, WM_MOUSEMOVE, 0, MAKELPARAM(static_cast<short>(pt.x), static_cast<short>(pt.y)));
    }
}

int IntegerScaleFeature::ScaleDownCoord(int value) const {
    if (value >= 0) {
        return value / scale_;
    }
    // Arithmetic floor division (matches x86 sar 1 when scale == 2) for negative drag coords.
    return -((-value + scale_ - 1) / scale_);
}

bool IntegerScaleFeature::OnWndProc(HWND hwnd,
                                    UINT& msg,
                                    WPARAM& /*wParam*/,
                                    LPARAM& lParam,
                                    LRESULT& outResult) {
    if (!scalingActive_ || scale_ <= 1 || hwnd != activeHwnd_) {
        return false;
    }

    if (IsClientSpaceMouseMessage(msg)) {
        int px = GET_X_LPARAM(lParam);
        int py = GET_Y_LPARAM(lParam);
        int lx = ScaleDownCoord(px);
        int ly = ScaleDownCoord(py);
        lParam = MAKELPARAM(static_cast<short>(lx), static_cast<short>(ly));
        return false;
    }

    if (msg == WM_WINDOWPOSCHANGING && !resizingWindow_ && !IsIconic(hwnd)) {
        auto* wp = reinterpret_cast<WINDOWPOS*>(lParam);
        if (wp && (wp->flags & SWP_NOSIZE) == 0) {
            int targetW = 0;
            int targetH = 0;
            ComputeOuterSize(hwnd, targetW, targetH);
            if (wp->cx != targetW || wp->cy != targetH) {
                wp->cx = targetW;
                wp->cy = targetH;
                if (centerWindow_) {
                    ComputeCenteredOrigin(hwnd, targetW, targetH, wp->x, wp->y);
                    wp->flags &= ~SWP_NOMOVE;
                }
            }
        }
        return false;
    }

    if (msg == kWmDpiChanged) {
        // Keep the physical client rect strictly locked to logicalSize * scale across monitors.
        ApplyWindowSize(hwnd, false);
        outResult = 0;
        return true;
    }

    return false;
}

void IntegerScaleFeature::OnWndProcAfter(HWND hwnd,
                                         UINT msg,
                                         WPARAM /*wParam*/,
                                         LPARAM lParam,
                                         LRESULT& /*result*/) {
    if (!scalingActive_ || scale_ <= 1 || hwnd != activeHwnd_) {
        return;
    }

    if (msg == WM_GETMINMAXINFO && lParam != 0) {
        auto* mmi = reinterpret_cast<MINMAXINFO*>(lParam);
        int targetW = 0;
        int targetH = 0;
        ComputeOuterSize(hwnd, targetW, targetH);
        if (mmi->ptMaxTrackSize.x < targetW) {
            mmi->ptMaxTrackSize.x = targetW;
        }
        if (mmi->ptMaxTrackSize.y < targetH) {
            mmi->ptMaxTrackSize.y = targetH;
        }
    }
}
