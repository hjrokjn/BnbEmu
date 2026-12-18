#pragma once

#include "../feature.h"

class IntegerScaleFeature final : public IFeature {
public:
    IntegerScaleFeature(int scale, bool dpiAware, bool centerWindow);
    ~IntegerScaleFeature() override;

    const char* Name() const override { return "IntegerScale"; }

    void OnAttach() override;
    void OnDetach() override;

    void OnCreateDeviceBefore(HWND targetHwnd,
                              const D3DPRESENT_PARAMETERS& origPP,
                              D3DPRESENT_PARAMETERS& modPP) override;
    void OnCreateDeviceAfter(IDirect3DDevice9* realDevice,
                             HWND targetHwnd,
                             const D3DPRESENT_PARAMETERS& origPP,
                             const D3DPRESENT_PARAMETERS& modPP,
                             HRESULT hr) override;
    void OnDeviceDestroy(IDirect3DDevice9* realDevice) override;

    void OnResetBefore(IDirect3DDevice9* realDevice,
                       const D3DPRESENT_PARAMETERS& origPP,
                       D3DPRESENT_PARAMETERS& modPP) override;
    void OnResetAfter(IDirect3DDevice9* realDevice,
                      HWND targetHwnd,
                      const D3DPRESENT_PARAMETERS& origPP,
                      const D3DPRESENT_PARAMETERS& modPP,
                      HRESULT hr) override;

    void OnPresentBefore(IDirect3DDevice9* realDevice,
                         const RECT*& pSrcRect,
                         const RECT*& pDstRect,
                         HWND hDestWindowOverride,
                         RECT& srcRectStorage,
                         RECT& dstRectStorage) override;

    IDirect3DSurface9* OverrideBackBuffer(IDirect3DDevice9* realDevice) override;
    void OnSetRenderTarget(IDirect3DDevice9* realDevice,
                           DWORD rtIndex,
                           IDirect3DSurface9*& pRenderTarget) override;

    bool OnWndProc(HWND hwnd,
                   UINT& msg,
                   WPARAM& wParam,
                   LPARAM& lParam,
                   LRESULT& outResult) override;
    void OnWndProcAfter(HWND hwnd,
                        UINT msg,
                        WPARAM wParam,
                        LPARAM lParam,
                        LRESULT& result) override;

private:
    void EnableDpiAwareness();
    void PreparePresentParams(const D3DPRESENT_PARAMETERS& origPP, D3DPRESENT_PARAMETERS& modPP);
    bool CreateOffscreenTarget(IDirect3DDevice9* realDevice, const D3DPRESENT_PARAMETERS& origPP);
    void ReleaseOffscreenTarget();
    void ComputeOuterSize(HWND hwnd, int& outW, int& outH) const;
    void ComputeCenteredOrigin(HWND hwnd, int outerW, int outerH, int& outX, int& outY) const;
    void ApplyWindowSize(HWND hwnd, bool center);
    void SyncInitialCursor(HWND hwnd) const;
    int ScaleDownCoord(int value) const;

    int scale_ = 2;
    bool dpiAware_ = true;
    bool centerWindow_ = true;

    UINT logicalWidth_ = 800;
    UINT logicalHeight_ = 600;
    bool pendingScale_ = false;
    bool scalingActive_ = false;
    bool resizingWindow_ = false;
    bool stretchWarned_ = false;

    HWND activeHwnd_ = nullptr;
    IDirect3DSurface9* offscreenRT_ = nullptr;
};
