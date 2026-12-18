#pragma once

#include <d3d9.h>
#include <windows.h>

#include <memory>
#include <vector>

// Base hook interface for modular proxy features.
// All IDirect3DDevice9* pointers supplied to feature callbacks point to the
// underlying real system device (never the proxy wrapper), avoiding recursion.
class IFeature {
public:
    virtual ~IFeature() = default;

    virtual const char* Name() const = 0;

    // Called inside DLL_PROCESS_ATTACH / DLL_PROCESS_DETACH.
    // Avoid LoadLibrary or blocking synchronization here (loader lock is held).
    virtual void OnAttach() {}
    virtual void OnDetach() {}

    // Called around IDirect3D9::CreateDevice. modPP is a writable copy sent to D3D9;
    // the caller's original D3DPRESENT_PARAMETERS is preserved untouched.
    virtual void OnCreateDeviceBefore(HWND /*targetHwnd*/,
                                      const D3DPRESENT_PARAMETERS& /*origPP*/,
                                      D3DPRESENT_PARAMETERS& /*modPP*/) {}
    virtual void OnCreateDeviceAfter(IDirect3DDevice9* /*realDevice*/,
                                     HWND /*targetHwnd*/,
                                     const D3DPRESENT_PARAMETERS& /*origPP*/,
                                     const D3DPRESENT_PARAMETERS& /*modPP*/,
                                     HRESULT /*hr*/) {}

    // Called right before the underlying device is released on refcount == 0.
    virtual void OnDeviceDestroy(IDirect3DDevice9* /*realDevice*/) {}

    // Called around IDirect3DDevice9::Reset. Release D3DPOOL_DEFAULT objects in Before.
    virtual void OnResetBefore(IDirect3DDevice9* /*realDevice*/,
                               const D3DPRESENT_PARAMETERS& /*origPP*/,
                               D3DPRESENT_PARAMETERS& /*modPP*/) {}
    virtual void OnResetAfter(IDirect3DDevice9* /*realDevice*/,
                              HWND /*targetHwnd*/,
                              const D3DPRESENT_PARAMETERS& /*origPP*/,
                              const D3DPRESENT_PARAMETERS& /*modPP*/,
                              HRESULT /*hr*/) {}

    // Called around IDirect3DDevice9::Present. Features may swap pSrcRect/pDstRect
    // via the storage rects and update the pointers.
    virtual void OnPresentBefore(IDirect3DDevice9* /*realDevice*/,
                                 const RECT*& /*pSrcRect*/,
                                 const RECT*& /*pDstRect*/,
                                 HWND /*hDestWindowOverride*/,
                                 RECT& /*srcRectStorage*/,
                                 RECT& /*dstRectStorage*/) {}
    virtual void OnPresentAfter(IDirect3DDevice9* /*realDevice*/, HRESULT /*hr*/) {}

    // Allows a feature owning a virtual backbuffer (e.g. offscreen RT) to expose it
    // cleanly to GetBackBuffer(0, 0, ...) and guard SetRenderTarget(0, ...).
    virtual IDirect3DSurface9* OverrideBackBuffer(IDirect3DDevice9* /*realDevice*/) {
        return nullptr;
    }
    virtual void OnSetRenderTarget(IDirect3DDevice9* /*realDevice*/,
                                   DWORD /*rtIndex*/,
                                   IDirect3DSurface9*& /*pRenderTarget*/) {}

    // Subclassed ANSI window procedure hooks for the active game device window.
    // Return true and set outResult to short-circuit forwarding to the original WndProc.
    virtual bool OnWndProc(HWND /*hwnd*/,
                           UINT& /*msg*/,
                           WPARAM& /*wParam*/,
                           LPARAM& /*lParam*/,
                           LRESULT& /*outResult*/) {
        return false;
    }
    virtual void OnWndProcAfter(HWND /*hwnd*/,
                                UINT /*msg*/,
                                WPARAM /*wParam*/,
                                LPARAM /*lParam*/,
                                LRESULT& /*result*/) {}
};

class FeatureRegistry {
public:
    static FeatureRegistry& Instance() {
        static FeatureRegistry instance;
        return instance;
    }

    void Register(std::unique_ptr<IFeature> feature) {
        if (feature) {
            features_.push_back(std::move(feature));
        }
    }

    void Clear() { features_.clear(); }

    const std::vector<std::unique_ptr<IFeature>>& All() const { return features_; }

private:
    FeatureRegistry() = default;
    std::vector<std::unique_ptr<IFeature>> features_;
};
