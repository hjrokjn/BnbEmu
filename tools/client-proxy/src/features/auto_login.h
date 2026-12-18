#pragma once

#include "../feature.h"

#include <cstdint>
#include <string>

class AutoLoginFeature final : public IFeature {
public:
    explicit AutoLoginFeature(std::string account);

    const char* Name() const override { return "AutoLogin"; }

    void OnAttach() override;
    void OnCreateDeviceAfter(IDirect3DDevice9* realDevice,
                             HWND targetHwnd,
                             const D3DPRESENT_PARAMETERS& origPP,
                             const D3DPRESENT_PARAMETERS& modPP,
                             HRESULT hr) override;
    void OnDeviceDestroy(IDirect3DDevice9* realDevice) override;
    void OnResetAfter(IDirect3DDevice9* realDevice,
                      HWND targetHwnd,
                      const D3DPRESENT_PARAMETERS& origPP,
                      const D3DPRESENT_PARAMETERS& modPP,
                      HRESULT hr) override;
    void OnPresentAfter(IDirect3DDevice9* realDevice, HRESULT hr) override;
    bool OnWndProc(HWND hwnd,
                   UINT& msg,
                   WPARAM& wParam,
                   LPARAM& lParam,
                   LRESULT& outResult) override;

private:
    std::string account_;
    bool signatureOk_ = false;
    bool posted_ = false;
    bool done_ = false;
    int readyFrames_ = 0;
    HWND activeHwnd_ = nullptr;
    std::uint64_t lastWaitSig_ = ~0ull;
};
