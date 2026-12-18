#include <initguid.h>
#include <d3d9.h>
#include <windows.h>

#include "config.h"
#include "d3d9_proxy.h"
#include "feature.h"
#include "log.h"

namespace {

using Direct3DCreate9Fn = IDirect3D9*(WINAPI*)(UINT SDKVersion);

struct RealExports {
    HMODULE module = nullptr;
    Direct3DCreate9Fn Direct3DCreate9 = nullptr;
    FARPROC Direct3DCreate9Ex = nullptr;
    FARPROC Direct3DCreate9On12 = nullptr;
    FARPROC Direct3DCreate9On12Ex = nullptr;
    FARPROC Direct3D9EnableMaximizedWindowedModeShim = nullptr;
    FARPROC Direct3DShaderValidatorCreate9 = nullptr;
    FARPROC PSGPError = nullptr;
    FARPROC PSGPSampleTexture = nullptr;
    FARPROC DebugSetLevel = nullptr;
    FARPROC DebugSetMute = nullptr;
    FARPROC D3DPERF_BeginEvent = nullptr;
    FARPROC D3DPERF_EndEvent = nullptr;
    FARPROC D3DPERF_GetStatus = nullptr;
    FARPROC D3DPERF_QueryRepeatFrame = nullptr;
    FARPROC D3DPERF_SetMarker = nullptr;
    FARPROC D3DPERF_SetOptions = nullptr;
    FARPROC D3DPERF_SetRegion = nullptr;
};

INIT_ONCE g_loadOnce = INIT_ONCE_STATIC_INIT;
RealExports g_real{};

BOOL CALLBACK LoadRealD3D9Once(PINIT_ONCE /*initOnce*/, PVOID /*param*/, PVOID* /*ctx*/) {
    wchar_t sysDir[MAX_PATH]{};
    UINT len = GetSystemDirectoryW(sysDir, _countof(sysDir));
    if (len == 0 || len >= _countof(sysDir) - 10) {
        return TRUE;
    }

    wchar_t fullPath[MAX_PATH]{};
    wsprintfW(fullPath, L"%s\\d3d9.dll", sysDir);
    g_real.module = LoadLibraryW(fullPath);
    if (!g_real.module) {
        logger::Write("d3d9_proxy: failed to load system d3d9.dll (err=%lu)", GetLastError());
        return TRUE;
    }

    auto load = [](const char* name) -> FARPROC {
        return GetProcAddress(g_real.module, name);
    };

    g_real.Direct3DCreate9 = reinterpret_cast<Direct3DCreate9Fn>(load("Direct3DCreate9"));
    g_real.Direct3DCreate9Ex = load("Direct3DCreate9Ex");
    g_real.Direct3DCreate9On12 = load("Direct3DCreate9On12");
    g_real.Direct3DCreate9On12Ex = load("Direct3DCreate9On12Ex");
    g_real.Direct3D9EnableMaximizedWindowedModeShim = load("Direct3D9EnableMaximizedWindowedModeShim");
    g_real.Direct3DShaderValidatorCreate9 = load("Direct3DShaderValidatorCreate9");
    g_real.PSGPError = load("PSGPError");
    g_real.PSGPSampleTexture = load("PSGPSampleTexture");
    g_real.DebugSetLevel = load("DebugSetLevel");
    g_real.DebugSetMute = load("DebugSetMute");
    g_real.D3DPERF_BeginEvent = load("D3DPERF_BeginEvent");
    g_real.D3DPERF_EndEvent = load("D3DPERF_EndEvent");
    g_real.D3DPERF_GetStatus = load("D3DPERF_GetStatus");
    g_real.D3DPERF_QueryRepeatFrame = load("D3DPERF_QueryRepeatFrame");
    g_real.D3DPERF_SetMarker = load("D3DPERF_SetMarker");
    g_real.D3DPERF_SetOptions = load("D3DPERF_SetOptions");
    g_real.D3DPERF_SetRegion = load("D3DPERF_SetRegion");
    return TRUE;
}

extern "C" void __cdecl EnsureRealD3D9() {
    InitOnceExecuteOnce(&g_loadOnce, LoadRealD3D9Once, nullptr, nullptr);
}

// Single shared ANSI WndProc hook dispatched to all registered features.
HWND g_hookedHwnd = nullptr;
WNDPROC g_origWndProc = nullptr;

LRESULT CALLBACK ProxyWndProcA(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    WNDPROC orig = g_origWndProc;

    if (msg == WM_NCDESTROY) {
        if (hwnd == g_hookedHwnd && orig) {
            auto current = reinterpret_cast<WNDPROC>(GetWindowLongPtrA(hwnd, GWLP_WNDPROC));
            if (current == ProxyWndProcA) {
                SetWindowLongPtrA(hwnd, GWLP_WNDPROC, reinterpret_cast<LONG_PTR>(orig));
            }
            g_hookedHwnd = nullptr;
            g_origWndProc = nullptr;
        }
        return orig ? CallWindowProcA(orig, hwnd, msg, wParam, lParam)
                    : DefWindowProcA(hwnd, msg, wParam, lParam);
    }

    const auto& features = FeatureRegistry::Instance().All();
    for (const auto& f : features) {
        LRESULT outResult = 0;
        if (f->OnWndProc(hwnd, msg, wParam, lParam, outResult)) {
            return outResult;
        }
    }

    LRESULT result = orig ? CallWindowProcA(orig, hwnd, msg, wParam, lParam)
                          : DefWindowProcA(hwnd, msg, wParam, lParam);

    for (const auto& f : features) {
        f->OnWndProcAfter(hwnd, msg, wParam, lParam, result);
    }
    return result;
}

void DetachWindow(HWND hwnd) {
    if (!g_hookedHwnd || (hwnd && hwnd != g_hookedHwnd)) {
        return;
    }
    if (IsWindow(g_hookedHwnd) && g_origWndProc) {
        auto current = reinterpret_cast<WNDPROC>(GetWindowLongPtrA(g_hookedHwnd, GWLP_WNDPROC));
        if (current == ProxyWndProcA) {
            SetWindowLongPtrA(g_hookedHwnd, GWLP_WNDPROC, reinterpret_cast<LONG_PTR>(g_origWndProc));
        }
    }
    g_hookedHwnd = nullptr;
    g_origWndProc = nullptr;
}

void AttachWindow(HWND hwnd) {
    if (!hwnd || !IsWindow(hwnd) || hwnd == g_hookedHwnd) {
        return;
    }
    DetachWindow(nullptr);
    g_origWndProc = reinterpret_cast<WNDPROC>(
        SetWindowLongPtrA(hwnd, GWLP_WNDPROC, reinterpret_cast<LONG_PTR>(ProxyWndProcA)));
    if (g_origWndProc) {
        g_hookedHwnd = hwnd;
        logger::Write("d3d9_proxy: subclassed ANSI WndProc for hwnd=%p", hwnd);
    }
}

class ProxyDirect3D9;

class ProxyDirect3DDevice9 final : public IDirect3DDevice9 {
public:
    ProxyDirect3DDevice9(ProxyDirect3D9* parent, IDirect3DDevice9* real, HWND hwnd);
    ~ProxyDirect3DDevice9();

    // IUnknown
    STDMETHOD(QueryInterface)(REFIID riid, void** ppvObj) override {
        if (!ppvObj) {
            return E_POINTER;
        }
        if (riid == IID_IUnknown || riid == IID_IDirect3DDevice9) {
            AddRef();
            *ppvObj = this;
            return S_OK;
        }
        return real_->QueryInterface(riid, ppvObj);
    }

    STDMETHOD_(ULONG, AddRef)() override {
        return static_cast<ULONG>(InterlockedIncrement(&refCount_));
    }

    STDMETHOD_(ULONG, Release)() override {
        ULONG ref = static_cast<ULONG>(InterlockedDecrement(&refCount_));
        if (ref == 0) {
            for (const auto& f : FeatureRegistry::Instance().All()) {
                f->OnDeviceDestroy(real_);
            }
            DetachWindow(hwnd_);
            delete this;
        }
        return ref;
    }

    // IDirect3DDevice9
    STDMETHOD(TestCooperativeLevel)() override { return real_->TestCooperativeLevel(); }
    STDMETHOD_(UINT, GetAvailableTextureMem)() override { return real_->GetAvailableTextureMem(); }
    STDMETHOD(EvictManagedResources)() override { return real_->EvictManagedResources(); }
    STDMETHOD(GetDirect3D)(IDirect3D9** ppD3D9) override;
    STDMETHOD(GetDeviceCaps)(D3DCAPS9* pCaps) override { return real_->GetDeviceCaps(pCaps); }
    STDMETHOD(GetDisplayMode)(UINT iSwapChain, D3DDISPLAYMODE* pMode) override {
        return real_->GetDisplayMode(iSwapChain, pMode);
    }
    STDMETHOD(GetCreationParameters)(D3DDEVICE_CREATION_PARAMETERS* pParameters) override {
        return real_->GetCreationParameters(pParameters);
    }
    STDMETHOD(SetCursorProperties)(UINT XHotSpot, UINT YHotSpot, IDirect3DSurface9* pCursorBitmap) override {
        return real_->SetCursorProperties(XHotSpot, YHotSpot, pCursorBitmap);
    }
    STDMETHOD_(void, SetCursorPosition)(int X, int Y, DWORD Flags) override {
        real_->SetCursorPosition(X, Y, Flags);
    }
    STDMETHOD_(BOOL, ShowCursor)(BOOL bShow) override { return real_->ShowCursor(bShow); }
    STDMETHOD(CreateAdditionalSwapChain)(D3DPRESENT_PARAMETERS* pPresentationParameters,
                                         IDirect3DSwapChain9** pSwapChain) override {
        return real_->CreateAdditionalSwapChain(pPresentationParameters, pSwapChain);
    }
    STDMETHOD(GetSwapChain)(UINT iSwapChain, IDirect3DSwapChain9** pSwapChain) override {
        return real_->GetSwapChain(iSwapChain, pSwapChain);
    }
    STDMETHOD_(UINT, GetNumberOfSwapChains)() override { return real_->GetNumberOfSwapChains(); }

    STDMETHOD(Reset)(D3DPRESENT_PARAMETERS* pPresentationParameters) override {
        if (!pPresentationParameters) {
            return real_->Reset(nullptr);
        }

        const D3DPRESENT_PARAMETERS origPP = *pPresentationParameters;
        D3DPRESENT_PARAMETERS modPP = origPP;
        HWND targetHwnd = modPP.hDeviceWindow ? modPP.hDeviceWindow : hwnd_;
        if (targetHwnd) {
            hwnd_ = targetHwnd;
            AttachWindow(hwnd_);
        }

        const auto& features = FeatureRegistry::Instance().All();
        for (const auto& f : features) {
            f->OnResetBefore(real_, origPP, modPP);
        }

        HRESULT hr = real_->Reset(&modPP);
        if (FAILED(hr) && origPP.Windowed &&
            (modPP.BackBufferWidth != origPP.BackBufferWidth ||
             modPP.BackBufferHeight != origPP.BackBufferHeight)) {
            logger::Write("d3d9_proxy: scaled Reset failed (0x%08lX), retrying unscaled",
                          static_cast<unsigned long>(hr));
            D3DPRESENT_PARAMETERS fallbackPP = origPP;
            hr = real_->Reset(&fallbackPP);
            for (const auto& f : features) {
                f->OnResetAfter(real_, hwnd_, origPP, fallbackPP, E_FAIL);
            }
            return hr;
        }

        for (const auto& f : features) {
            f->OnResetAfter(real_, hwnd_, origPP, modPP, hr);
        }
        return hr;
    }

    STDMETHOD(Present)(const RECT* pSourceRect,
                       const RECT* pDestRect,
                       HWND hDestWindowOverride,
                       const RGNDATA* pDirtyRegion) override {
        const RECT* src = pSourceRect;
        const RECT* dst = pDestRect;
        RECT srcStorage{};
        RECT dstStorage{};

        const auto& features = FeatureRegistry::Instance().All();
        for (const auto& f : features) {
            f->OnPresentBefore(real_, src, dst, hDestWindowOverride, srcStorage, dstStorage);
        }

        HRESULT hr = real_->Present(src, dst, hDestWindowOverride, pDirtyRegion);

        for (const auto& f : features) {
            f->OnPresentAfter(real_, hr);
        }
        return hr;
    }

    STDMETHOD(GetBackBuffer)(UINT iSwapChain,
                             UINT iBackBuffer,
                             D3DBACKBUFFER_TYPE Type,
                             IDirect3DSurface9** ppBackBuffer) override {
        if (ppBackBuffer && iSwapChain == 0 && iBackBuffer == 0 && Type == D3DBACKBUFFER_TYPE_MONO) {
            for (const auto& f : FeatureRegistry::Instance().All()) {
                if (IDirect3DSurface9* surf = f->OverrideBackBuffer(real_)) {
                    surf->AddRef();
                    *ppBackBuffer = surf;
                    return D3D_OK;
                }
            }
        }
        return real_->GetBackBuffer(iSwapChain, iBackBuffer, Type, ppBackBuffer);
    }

    STDMETHOD(GetRasterStatus)(UINT iSwapChain, D3DRASTER_STATUS* pRasterStatus) override {
        return real_->GetRasterStatus(iSwapChain, pRasterStatus);
    }
    STDMETHOD(SetDialogBoxMode)(BOOL bEnableDialogs) override {
        return real_->SetDialogBoxMode(bEnableDialogs);
    }
    STDMETHOD_(void, SetGammaRamp)(UINT iSwapChain, DWORD Flags, const D3DGAMMARAMP* pRamp) override {
        real_->SetGammaRamp(iSwapChain, Flags, pRamp);
    }
    STDMETHOD_(void, GetGammaRamp)(UINT iSwapChain, D3DGAMMARAMP* pRamp) override {
        real_->GetGammaRamp(iSwapChain, pRamp);
    }
    STDMETHOD(CreateTexture)(UINT Width,
                             UINT Height,
                             UINT Levels,
                             DWORD Usage,
                             D3DFORMAT Format,
                             D3DPOOL Pool,
                             IDirect3DTexture9** ppTexture,
                             HANDLE* pSharedHandle) override {
        return real_->CreateTexture(Width, Height, Levels, Usage, Format, Pool, ppTexture, pSharedHandle);
    }
    STDMETHOD(CreateVolumeTexture)(UINT Width,
                                   UINT Height,
                                   UINT Depth,
                                   UINT Levels,
                                   DWORD Usage,
                                   D3DFORMAT Format,
                                   D3DPOOL Pool,
                                   IDirect3DVolumeTexture9** ppVolumeTexture,
                                   HANDLE* pSharedHandle) override {
        return real_->CreateVolumeTexture(
            Width, Height, Depth, Levels, Usage, Format, Pool, ppVolumeTexture, pSharedHandle);
    }
    STDMETHOD(CreateCubeTexture)(UINT EdgeLength,
                                 UINT Levels,
                                 DWORD Usage,
                                 D3DFORMAT Format,
                                 D3DPOOL Pool,
                                 IDirect3DCubeTexture9** ppCubeTexture,
                                 HANDLE* pSharedHandle) override {
        return real_->CreateCubeTexture(EdgeLength, Levels, Usage, Format, Pool, ppCubeTexture, pSharedHandle);
    }
    STDMETHOD(CreateVertexBuffer)(UINT Length,
                                  DWORD Usage,
                                  DWORD FVF,
                                  D3DPOOL Pool,
                                  IDirect3DVertexBuffer9** ppVertexBuffer,
                                  HANDLE* pSharedHandle) override {
        return real_->CreateVertexBuffer(Length, Usage, FVF, Pool, ppVertexBuffer, pSharedHandle);
    }
    STDMETHOD(CreateIndexBuffer)(UINT Length,
                                 DWORD Usage,
                                 D3DFORMAT Format,
                                 D3DPOOL Pool,
                                 IDirect3DIndexBuffer9** ppIndexBuffer,
                                 HANDLE* pSharedHandle) override {
        return real_->CreateIndexBuffer(Length, Usage, Format, Pool, ppIndexBuffer, pSharedHandle);
    }
    STDMETHOD(CreateRenderTarget)(UINT Width,
                                  UINT Height,
                                  D3DFORMAT Format,
                                  D3DMULTISAMPLE_TYPE MultiSample,
                                  DWORD MultisampleQuality,
                                  BOOL Lockable,
                                  IDirect3DSurface9** ppSurface,
                                  HANDLE* pSharedHandle) override {
        return real_->CreateRenderTarget(
            Width, Height, Format, MultiSample, MultisampleQuality, Lockable, ppSurface, pSharedHandle);
    }
    STDMETHOD(CreateDepthStencilSurface)(UINT Width,
                                         UINT Height,
                                         D3DFORMAT Format,
                                         D3DMULTISAMPLE_TYPE MultiSample,
                                         DWORD MultisampleQuality,
                                         BOOL Discard,
                                         IDirect3DSurface9** ppSurface,
                                         HANDLE* pSharedHandle) override {
        return real_->CreateDepthStencilSurface(
            Width, Height, Format, MultiSample, MultisampleQuality, Discard, ppSurface, pSharedHandle);
    }
    STDMETHOD(UpdateSurface)(IDirect3DSurface9* pSourceSurface,
                             const RECT* pSourceRect,
                             IDirect3DSurface9* pDestinationSurface,
                             const POINT* pDestPoint) override {
        return real_->UpdateSurface(pSourceSurface, pSourceRect, pDestinationSurface, pDestPoint);
    }
    STDMETHOD(UpdateTexture)(IDirect3DBaseTexture9* pSourceTexture,
                             IDirect3DBaseTexture9* pDestinationTexture) override {
        return real_->UpdateTexture(pSourceTexture, pDestinationTexture);
    }
    STDMETHOD(GetRenderTargetData)(IDirect3DSurface9* pRenderTarget,
                                   IDirect3DSurface9* pDestSurface) override {
        return real_->GetRenderTargetData(pRenderTarget, pDestSurface);
    }
    STDMETHOD(GetFrontBufferData)(UINT iSwapChain, IDirect3DSurface9* pDestSurface) override {
        return real_->GetFrontBufferData(iSwapChain, pDestSurface);
    }
    STDMETHOD(StretchRect)(IDirect3DSurface9* pSourceSurface,
                           const RECT* pSourceRect,
                           IDirect3DSurface9* pDestSurface,
                           const RECT* pDestRect,
                           D3DTEXTUREFILTERTYPE Filter) override {
        return real_->StretchRect(pSourceSurface, pSourceRect, pDestSurface, pDestRect, Filter);
    }
    STDMETHOD(ColorFill)(IDirect3DSurface9* pSurface, const RECT* pRect, D3DCOLOR color) override {
        return real_->ColorFill(pSurface, pRect, color);
    }
    STDMETHOD(CreateOffscreenPlainSurface)(UINT Width,
                                           UINT Height,
                                           D3DFORMAT Format,
                                           D3DPOOL Pool,
                                           IDirect3DSurface9** ppSurface,
                                           HANDLE* pSharedHandle) override {
        return real_->CreateOffscreenPlainSurface(Width, Height, Format, Pool, ppSurface, pSharedHandle);
    }
    STDMETHOD(SetRenderTarget)(DWORD RenderTargetIndex, IDirect3DSurface9* pRenderTarget) override {
        for (const auto& f : FeatureRegistry::Instance().All()) {
            f->OnSetRenderTarget(real_, RenderTargetIndex, pRenderTarget);
        }
        return real_->SetRenderTarget(RenderTargetIndex, pRenderTarget);
    }
    STDMETHOD(GetRenderTarget)(DWORD RenderTargetIndex, IDirect3DSurface9** ppRenderTarget) override {
        return real_->GetRenderTarget(RenderTargetIndex, ppRenderTarget);
    }
    STDMETHOD(SetDepthStencilSurface)(IDirect3DSurface9* pNewZStencil) override {
        return real_->SetDepthStencilSurface(pNewZStencil);
    }
    STDMETHOD(GetDepthStencilSurface)(IDirect3DSurface9** ppZStencilSurface) override {
        return real_->GetDepthStencilSurface(ppZStencilSurface);
    }
    STDMETHOD(BeginScene)() override { return real_->BeginScene(); }
    STDMETHOD(EndScene)() override { return real_->EndScene(); }
    STDMETHOD(Clear)(DWORD Count, const D3DRECT* pRects, DWORD Flags, D3DCOLOR Color, float Z, DWORD Stencil) override {
        return real_->Clear(Count, pRects, Flags, Color, Z, Stencil);
    }
    STDMETHOD(SetTransform)(D3DTRANSFORMSTATETYPE State, const D3DMATRIX* pMatrix) override {
        return real_->SetTransform(State, pMatrix);
    }
    STDMETHOD(GetTransform)(D3DTRANSFORMSTATETYPE State, D3DMATRIX* pMatrix) override {
        return real_->GetTransform(State, pMatrix);
    }
    STDMETHOD(MultiplyTransform)(D3DTRANSFORMSTATETYPE State, const D3DMATRIX* pMatrix) override {
        return real_->MultiplyTransform(State, pMatrix);
    }
    STDMETHOD(SetViewport)(const D3DVIEWPORT9* pViewport) override { return real_->SetViewport(pViewport); }
    STDMETHOD(GetViewport)(D3DVIEWPORT9* pViewport) override { return real_->GetViewport(pViewport); }
    STDMETHOD(SetMaterial)(const D3DMATERIAL9* pMaterial) override { return real_->SetMaterial(pMaterial); }
    STDMETHOD(GetMaterial)(D3DMATERIAL9* pMaterial) override { return real_->GetMaterial(pMaterial); }
    STDMETHOD(SetLight)(DWORD Index, const D3DLIGHT9* pLight) override { return real_->SetLight(Index, pLight); }
    STDMETHOD(GetLight)(DWORD Index, D3DLIGHT9* pLight) override { return real_->GetLight(Index, pLight); }
    STDMETHOD(LightEnable)(DWORD Index, BOOL Enable) override { return real_->LightEnable(Index, Enable); }
    STDMETHOD(GetLightEnable)(DWORD Index, BOOL* pEnable) override { return real_->GetLightEnable(Index, pEnable); }
    STDMETHOD(SetClipPlane)(DWORD Index, const float* pPlane) override { return real_->SetClipPlane(Index, pPlane); }
    STDMETHOD(GetClipPlane)(DWORD Index, float* pPlane) override { return real_->GetClipPlane(Index, pPlane); }
    STDMETHOD(SetRenderState)(D3DRENDERSTATETYPE State, DWORD Value) override {
        return real_->SetRenderState(State, Value);
    }
    STDMETHOD(GetRenderState)(D3DRENDERSTATETYPE State, DWORD* pValue) override {
        return real_->GetRenderState(State, pValue);
    }
    STDMETHOD(CreateStateBlock)(D3DSTATEBLOCKTYPE Type, IDirect3DStateBlock9** ppSB) override {
        return real_->CreateStateBlock(Type, ppSB);
    }
    STDMETHOD(BeginStateBlock)() override { return real_->BeginStateBlock(); }
    STDMETHOD(EndStateBlock)(IDirect3DStateBlock9** ppSB) override { return real_->EndStateBlock(ppSB); }
    STDMETHOD(SetClipStatus)(const D3DCLIPSTATUS9* pClipStatus) override {
        return real_->SetClipStatus(pClipStatus);
    }
    STDMETHOD(GetClipStatus)(D3DCLIPSTATUS9* pClipStatus) override { return real_->GetClipStatus(pClipStatus); }
    STDMETHOD(GetTexture)(DWORD Stage, IDirect3DBaseTexture9** ppTexture) override {
        return real_->GetTexture(Stage, ppTexture);
    }
    STDMETHOD(SetTexture)(DWORD Stage, IDirect3DBaseTexture9* pTexture) override {
        return real_->SetTexture(Stage, pTexture);
    }
    STDMETHOD(GetTextureStageState)(DWORD Stage, D3DTEXTURESTAGESTATETYPE Type, DWORD* pValue) override {
        return real_->GetTextureStageState(Stage, Type, pValue);
    }
    STDMETHOD(SetTextureStageState)(DWORD Stage, D3DTEXTURESTAGESTATETYPE Type, DWORD Value) override {
        return real_->SetTextureStageState(Stage, Type, Value);
    }
    STDMETHOD(GetSamplerState)(DWORD Sampler, D3DSAMPLERSTATETYPE Type, DWORD* pValue) override {
        return real_->GetSamplerState(Sampler, Type, pValue);
    }
    STDMETHOD(SetSamplerState)(DWORD Sampler, D3DSAMPLERSTATETYPE Type, DWORD Value) override {
        return real_->SetSamplerState(Sampler, Type, Value);
    }
    STDMETHOD(ValidateDevice)(DWORD* pNumPasses) override { return real_->ValidateDevice(pNumPasses); }
    STDMETHOD(SetPaletteEntries)(UINT PaletteNumber, const PALETTEENTRY* pEntries) override {
        return real_->SetPaletteEntries(PaletteNumber, pEntries);
    }
    STDMETHOD(GetPaletteEntries)(UINT PaletteNumber, PALETTEENTRY* pEntries) override {
        return real_->GetPaletteEntries(PaletteNumber, pEntries);
    }
    STDMETHOD(SetCurrentTexturePalette)(UINT PaletteNumber) override {
        return real_->SetCurrentTexturePalette(PaletteNumber);
    }
    STDMETHOD(GetCurrentTexturePalette)(UINT* PaletteNumber) override {
        return real_->GetCurrentTexturePalette(PaletteNumber);
    }
    STDMETHOD(SetScissorRect)(const RECT* pRect) override { return real_->SetScissorRect(pRect); }
    STDMETHOD(GetScissorRect)(RECT* pRect) override { return real_->GetScissorRect(pRect); }
    STDMETHOD(SetSoftwareVertexProcessing)(BOOL bSoftware) override {
        return real_->SetSoftwareVertexProcessing(bSoftware);
    }
    STDMETHOD_(BOOL, GetSoftwareVertexProcessing)() override { return real_->GetSoftwareVertexProcessing(); }
    STDMETHOD(SetNPatchMode)(float nSegments) override { return real_->SetNPatchMode(nSegments); }
    STDMETHOD_(float, GetNPatchMode)() override { return real_->GetNPatchMode(); }
    STDMETHOD(DrawPrimitive)(D3DPRIMITIVETYPE PrimitiveType, UINT StartVertex, UINT PrimitiveCount) override {
        return real_->DrawPrimitive(PrimitiveType, StartVertex, PrimitiveCount);
    }
    STDMETHOD(DrawIndexedPrimitive)(D3DPRIMITIVETYPE PrimitiveType,
                                    INT BaseVertexIndex,
                                    UINT MinVertexIndex,
                                    UINT NumVertices,
                                    UINT startIndex,
                                    UINT primCount) override {
        return real_->DrawIndexedPrimitive(
            PrimitiveType, BaseVertexIndex, MinVertexIndex, NumVertices, startIndex, primCount);
    }
    STDMETHOD(DrawPrimitiveUP)(D3DPRIMITIVETYPE PrimitiveType,
                               UINT PrimitiveCount,
                               const void* pVertexStreamZeroData,
                               UINT VertexStreamZeroStride) override {
        return real_->DrawPrimitiveUP(PrimitiveType, PrimitiveCount, pVertexStreamZeroData, VertexStreamZeroStride);
    }
    STDMETHOD(DrawIndexedPrimitiveUP)(D3DPRIMITIVETYPE PrimitiveType,
                                      UINT MinVertexIndex,
                                      UINT NumVertices,
                                      UINT PrimitiveCount,
                                      const void* pIndexData,
                                      D3DFORMAT IndexDataFormat,
                                      const void* pVertexStreamZeroData,
                                      UINT VertexStreamZeroStride) override {
        return real_->DrawIndexedPrimitiveUP(PrimitiveType,
                                             MinVertexIndex,
                                             NumVertices,
                                             PrimitiveCount,
                                             pIndexData,
                                             IndexDataFormat,
                                             pVertexStreamZeroData,
                                             VertexStreamZeroStride);
    }
    STDMETHOD(ProcessVertices)(UINT SrcStartIndex,
                               UINT DestIndex,
                               UINT VertexCount,
                               IDirect3DVertexBuffer9* pDestBuffer,
                               IDirect3DVertexDeclaration9* pVertexDecl,
                               DWORD Flags) override {
        return real_->ProcessVertices(SrcStartIndex, DestIndex, VertexCount, pDestBuffer, pVertexDecl, Flags);
    }
    STDMETHOD(CreateVertexDeclaration)(const D3DVERTEXELEMENT9* pVertexElements,
                                       IDirect3DVertexDeclaration9** ppDecl) override {
        return real_->CreateVertexDeclaration(pVertexElements, ppDecl);
    }
    STDMETHOD(SetVertexDeclaration)(IDirect3DVertexDeclaration9* pDecl) override {
        return real_->SetVertexDeclaration(pDecl);
    }
    STDMETHOD(GetVertexDeclaration)(IDirect3DVertexDeclaration9** ppDecl) override {
        return real_->GetVertexDeclaration(ppDecl);
    }
    STDMETHOD(SetFVF)(DWORD FVF) override { return real_->SetFVF(FVF); }
    STDMETHOD(GetFVF)(DWORD* pFVF) override { return real_->GetFVF(pFVF); }
    STDMETHOD(CreateVertexShader)(const DWORD* pFunction, IDirect3DVertexShader9** ppShader) override {
        return real_->CreateVertexShader(pFunction, ppShader);
    }
    STDMETHOD(SetVertexShader)(IDirect3DVertexShader9* pShader) override {
        return real_->SetVertexShader(pShader);
    }
    STDMETHOD(GetVertexShader)(IDirect3DVertexShader9** ppShader) override {
        return real_->GetVertexShader(ppShader);
    }
    STDMETHOD(SetVertexShaderConstantF)(UINT StartRegister, const float* pConstantData, UINT Vector4fCount) override {
        return real_->SetVertexShaderConstantF(StartRegister, pConstantData, Vector4fCount);
    }
    STDMETHOD(GetVertexShaderConstantF)(UINT StartRegister, float* pConstantData, UINT Vector4fCount) override {
        return real_->GetVertexShaderConstantF(StartRegister, pConstantData, Vector4fCount);
    }
    STDMETHOD(SetVertexShaderConstantI)(UINT StartRegister, const int* pConstantData, UINT Vector4iCount) override {
        return real_->SetVertexShaderConstantI(StartRegister, pConstantData, Vector4iCount);
    }
    STDMETHOD(GetVertexShaderConstantI)(UINT StartRegister, int* pConstantData, UINT Vector4iCount) override {
        return real_->GetVertexShaderConstantI(StartRegister, pConstantData, Vector4iCount);
    }
    STDMETHOD(SetVertexShaderConstantB)(UINT StartRegister, const BOOL* pConstantData, UINT BoolCount) override {
        return real_->SetVertexShaderConstantB(StartRegister, pConstantData, BoolCount);
    }
    STDMETHOD(GetVertexShaderConstantB)(UINT StartRegister, BOOL* pConstantData, UINT BoolCount) override {
        return real_->GetVertexShaderConstantB(StartRegister, pConstantData, BoolCount);
    }
    STDMETHOD(SetStreamSource)(UINT StreamNumber,
                               IDirect3DVertexBuffer9* pStreamData,
                               UINT OffsetInBytes,
                               UINT Stride) override {
        return real_->SetStreamSource(StreamNumber, pStreamData, OffsetInBytes, Stride);
    }
    STDMETHOD(GetStreamSource)(UINT StreamNumber,
                               IDirect3DVertexBuffer9** ppStreamData,
                               UINT* pOffsetInBytes,
                               UINT* pStride) override {
        return real_->GetStreamSource(StreamNumber, ppStreamData, pOffsetInBytes, pStride);
    }
    STDMETHOD(SetStreamSourceFreq)(UINT StreamNumber, UINT Setting) override {
        return real_->SetStreamSourceFreq(StreamNumber, Setting);
    }
    STDMETHOD(GetStreamSourceFreq)(UINT StreamNumber, UINT* pSetting) override {
        return real_->GetStreamSourceFreq(StreamNumber, pSetting);
    }
    STDMETHOD(SetIndices)(IDirect3DIndexBuffer9* pIndexData) override { return real_->SetIndices(pIndexData); }
    STDMETHOD(GetIndices)(IDirect3DIndexBuffer9** ppIndexData) override { return real_->GetIndices(ppIndexData); }
    STDMETHOD(CreatePixelShader)(const DWORD* pFunction, IDirect3DPixelShader9** ppShader) override {
        return real_->CreatePixelShader(pFunction, ppShader);
    }
    STDMETHOD(SetPixelShader)(IDirect3DPixelShader9* pShader) override { return real_->SetPixelShader(pShader); }
    STDMETHOD(GetPixelShader)(IDirect3DPixelShader9** ppShader) override { return real_->GetPixelShader(ppShader); }
    STDMETHOD(SetPixelShaderConstantF)(UINT StartRegister, const float* pConstantData, UINT Vector4fCount) override {
        return real_->SetPixelShaderConstantF(StartRegister, pConstantData, Vector4fCount);
    }
    STDMETHOD(GetPixelShaderConstantF)(UINT StartRegister, float* pConstantData, UINT Vector4fCount) override {
        return real_->GetPixelShaderConstantF(StartRegister, pConstantData, Vector4fCount);
    }
    STDMETHOD(SetPixelShaderConstantI)(UINT StartRegister, const int* pConstantData, UINT Vector4iCount) override {
        return real_->SetPixelShaderConstantI(StartRegister, pConstantData, Vector4iCount);
    }
    STDMETHOD(GetPixelShaderConstantI)(UINT StartRegister, int* pConstantData, UINT Vector4iCount) override {
        return real_->GetPixelShaderConstantI(StartRegister, pConstantData, Vector4iCount);
    }
    STDMETHOD(SetPixelShaderConstantB)(UINT StartRegister, const BOOL* pConstantData, UINT BoolCount) override {
        return real_->SetPixelShaderConstantB(StartRegister, pConstantData, BoolCount);
    }
    STDMETHOD(GetPixelShaderConstantB)(UINT StartRegister, BOOL* pConstantData, UINT BoolCount) override {
        return real_->GetPixelShaderConstantB(StartRegister, pConstantData, BoolCount);
    }
    STDMETHOD(DrawRectPatch)(UINT Handle, const float* pNumSegs, const D3DRECTPATCH_INFO* pRectPatchInfo) override {
        return real_->DrawRectPatch(Handle, pNumSegs, pRectPatchInfo);
    }
    STDMETHOD(DrawTriPatch)(UINT Handle, const float* pNumSegs, const D3DTRIPATCH_INFO* pTriPatchInfo) override {
        return real_->DrawTriPatch(Handle, pNumSegs, pTriPatchInfo);
    }
    STDMETHOD(DeletePatch)(UINT Handle) override { return real_->DeletePatch(Handle); }
    STDMETHOD(CreateQuery)(D3DQUERYTYPE Type, IDirect3DQuery9** ppQuery) override {
        return real_->CreateQuery(Type, ppQuery);
    }

private:
    ProxyDirect3D9* parent_ = nullptr;
    IDirect3DDevice9* real_ = nullptr;
    HWND hwnd_ = nullptr;
    volatile LONG refCount_ = 1;
};

class ProxyDirect3D9 final : public IDirect3D9 {
public:
    explicit ProxyDirect3D9(IDirect3D9* real) : real_(real) {}
    ~ProxyDirect3D9() {
        if (real_) {
            real_->Release();
            real_ = nullptr;
        }
    }

    // IUnknown
    STDMETHOD(QueryInterface)(REFIID riid, void** ppvObj) override {
        if (!ppvObj) {
            return E_POINTER;
        }
        if (riid == IID_IUnknown || riid == IID_IDirect3D9) {
            AddRef();
            *ppvObj = this;
            return S_OK;
        }
        return real_->QueryInterface(riid, ppvObj);
    }

    STDMETHOD_(ULONG, AddRef)() override {
        return static_cast<ULONG>(InterlockedIncrement(&refCount_));
    }

    STDMETHOD_(ULONG, Release)() override {
        ULONG ref = static_cast<ULONG>(InterlockedDecrement(&refCount_));
        if (ref == 0) {
            delete this;
        }
        return ref;
    }

    // IDirect3D9
    STDMETHOD(RegisterSoftwareDevice)(void* pInitializeFunction) override {
        return real_->RegisterSoftwareDevice(pInitializeFunction);
    }
    STDMETHOD_(UINT, GetAdapterCount)() override { return real_->GetAdapterCount(); }
    STDMETHOD(GetAdapterIdentifier)(UINT Adapter, DWORD Flags, D3DADAPTER_IDENTIFIER9* pIdentifier) override {
        return real_->GetAdapterIdentifier(Adapter, Flags, pIdentifier);
    }
    STDMETHOD_(UINT, GetAdapterModeCount)(UINT Adapter, D3DFORMAT Format) override {
        return real_->GetAdapterModeCount(Adapter, Format);
    }
    STDMETHOD(EnumAdapterModes)(UINT Adapter, D3DFORMAT Format, UINT Mode, D3DDISPLAYMODE* pMode) override {
        return real_->EnumAdapterModes(Adapter, Format, Mode, pMode);
    }
    STDMETHOD(GetAdapterDisplayMode)(UINT Adapter, D3DDISPLAYMODE* pMode) override {
        return real_->GetAdapterDisplayMode(Adapter, pMode);
    }
    STDMETHOD(CheckDeviceType)(UINT Adapter,
                               D3DDEVTYPE DevType,
                               D3DFORMAT AdapterFormat,
                               D3DFORMAT BackBufferFormat,
                               BOOL bWindowed) override {
        return real_->CheckDeviceType(Adapter, DevType, AdapterFormat, BackBufferFormat, bWindowed);
    }
    STDMETHOD(CheckDeviceFormat)(UINT Adapter,
                                 D3DDEVTYPE DeviceType,
                                 D3DFORMAT AdapterFormat,
                                 DWORD Usage,
                                 D3DRESOURCETYPE RType,
                                 D3DFORMAT CheckFormat) override {
        return real_->CheckDeviceFormat(Adapter, DeviceType, AdapterFormat, Usage, RType, CheckFormat);
    }
    STDMETHOD(CheckDeviceMultiSampleType)(UINT Adapter,
                                          D3DDEVTYPE DeviceType,
                                          D3DFORMAT SurfaceFormat,
                                          BOOL Windowed,
                                          D3DMULTISAMPLE_TYPE MultiSampleType,
                                          DWORD* pQualityLevels) override {
        return real_->CheckDeviceMultiSampleType(
            Adapter, DeviceType, SurfaceFormat, Windowed, MultiSampleType, pQualityLevels);
    }
    STDMETHOD(CheckDepthStencilMatch)(UINT Adapter,
                                      D3DDEVTYPE DeviceType,
                                      D3DFORMAT AdapterFormat,
                                      D3DFORMAT RenderTargetFormat,
                                      D3DFORMAT DepthStencilFormat) override {
        return real_->CheckDepthStencilMatch(
            Adapter, DeviceType, AdapterFormat, RenderTargetFormat, DepthStencilFormat);
    }
    STDMETHOD(CheckDeviceFormatConversion)(UINT Adapter,
                                           D3DDEVTYPE DeviceType,
                                           D3DFORMAT SourceFormat,
                                           D3DFORMAT TargetFormat) override {
        return real_->CheckDeviceFormatConversion(Adapter, DeviceType, SourceFormat, TargetFormat);
    }
    STDMETHOD(GetDeviceCaps)(UINT Adapter, D3DDEVTYPE DeviceType, D3DCAPS9* pCaps) override {
        return real_->GetDeviceCaps(Adapter, DeviceType, pCaps);
    }
    STDMETHOD_(HMONITOR, GetAdapterMonitor)(UINT Adapter) override {
        return real_->GetAdapterMonitor(Adapter);
    }

    STDMETHOD(CreateDevice)(UINT Adapter,
                            D3DDEVTYPE DeviceType,
                            HWND hFocusWindow,
                            DWORD BehaviorFlags,
                            D3DPRESENT_PARAMETERS* pPresentationParameters,
                            IDirect3DDevice9** ppReturnedDeviceInterface) override {
        if (!pPresentationParameters || !ppReturnedDeviceInterface) {
            return real_->CreateDevice(
                Adapter, DeviceType, hFocusWindow, BehaviorFlags, pPresentationParameters, ppReturnedDeviceInterface);
        }

        const D3DPRESENT_PARAMETERS origPP = *pPresentationParameters;
        D3DPRESENT_PARAMETERS modPP = origPP;
        HWND targetHwnd = modPP.hDeviceWindow ? modPP.hDeviceWindow : hFocusWindow;

        const auto& features = FeatureRegistry::Instance().All();
        for (const auto& f : features) {
            f->OnCreateDeviceBefore(targetHwnd, origPP, modPP);
        }

        IDirect3DDevice9* realDevice = nullptr;
        bool fellBack = false;
        HRESULT hr = real_->CreateDevice(Adapter, DeviceType, hFocusWindow, BehaviorFlags, &modPP, &realDevice);
        if (FAILED(hr) && origPP.Windowed &&
            (modPP.BackBufferWidth != origPP.BackBufferWidth ||
             modPP.BackBufferHeight != origPP.BackBufferHeight)) {
            logger::Write("d3d9_proxy: scaled CreateDevice failed (0x%08lX), retrying unscaled",
                          static_cast<unsigned long>(hr));
            D3DPRESENT_PARAMETERS fallbackPP = origPP;
            hr = real_->CreateDevice(Adapter, DeviceType, hFocusWindow, BehaviorFlags, &fallbackPP, &realDevice);
            fellBack = true;
        }

        if (SUCCEEDED(hr) && realDevice) {
            // Attach WndProc before OnCreateDeviceAfter so WM_GETMINMAXINFO is active during initial resize.
            AttachWindow(targetHwnd);
        }

        for (const auto& f : features) {
            f->OnCreateDeviceAfter(realDevice, targetHwnd, origPP, modPP, fellBack ? E_FAIL : hr);
        }

        if (SUCCEEDED(hr) && realDevice) {
            *ppReturnedDeviceInterface = new ProxyDirect3DDevice9(this, realDevice, targetHwnd);
        } else {
            *ppReturnedDeviceInterface = nullptr;
        }
        return hr;
    }

private:
    IDirect3D9* real_ = nullptr;
    volatile LONG refCount_ = 1;
};

ProxyDirect3DDevice9::ProxyDirect3DDevice9(ProxyDirect3D9* parent, IDirect3DDevice9* real, HWND hwnd)
    : parent_(parent), real_(real), hwnd_(hwnd) {
    if (parent_) {
        parent_->AddRef();
    }
}

ProxyDirect3DDevice9::~ProxyDirect3DDevice9() {
    if (real_) {
        real_->Release();
        real_ = nullptr;
    }
    if (parent_) {
        parent_->Release();
        parent_ = nullptr;
    }
}

STDMETHODIMP ProxyDirect3DDevice9::GetDirect3D(IDirect3D9** ppD3D9) {
    if (!ppD3D9) {
        return E_POINTER;
    }
    parent_->AddRef();
    *ppD3D9 = parent_;
    return D3D_OK;
}

}  // namespace

namespace d3d9_proxy {

void Shutdown() {
    DetachWindow(nullptr);
    if (g_real.module) {
        FreeLibrary(g_real.module);
        g_real = RealExports{};
    }
}

}  // namespace d3d9_proxy

extern "C" IDirect3D9* WINAPI Proxy_Direct3DCreate9(UINT SDKVersion) {
    EnsureRealD3D9();
    if (!g_real.Direct3DCreate9) {
        return nullptr;
    }

    IDirect3D9* real = g_real.Direct3DCreate9(SDKVersion);
    if (!real) {
        return nullptr;
    }

    if (!config::Get().enabled) {
        return real;
    }

    return new ProxyDirect3D9(real);
}

#define DEFINE_D3D9_FORWARD(name)                         \
    extern "C" __declspec(naked) void __cdecl Proxy_##name() { \
        __asm { mov eax, g_real.name }                    \
        __asm { test eax, eax }                           \
        __asm { jnz ready }                               \
        __asm { pushad }                                  \
        __asm { pushfd }                                  \
        __asm { call EnsureRealD3D9 }                     \
        __asm { popfd }                                   \
        __asm { popad }                                   \
        __asm { mov eax, g_real.name }                    \
        __asm { test eax, eax }                           \
        __asm { jz missing }                              \
    __asm ready:                                          \
        __asm { jmp eax }                                 \
    __asm missing:                                        \
        __asm { ret }                                     \
    }

DEFINE_D3D9_FORWARD(Direct3DCreate9Ex)
DEFINE_D3D9_FORWARD(Direct3DCreate9On12)
DEFINE_D3D9_FORWARD(Direct3DCreate9On12Ex)
DEFINE_D3D9_FORWARD(Direct3D9EnableMaximizedWindowedModeShim)
DEFINE_D3D9_FORWARD(Direct3DShaderValidatorCreate9)
DEFINE_D3D9_FORWARD(PSGPError)
DEFINE_D3D9_FORWARD(PSGPSampleTexture)
DEFINE_D3D9_FORWARD(DebugSetLevel)
DEFINE_D3D9_FORWARD(DebugSetMute)
DEFINE_D3D9_FORWARD(D3DPERF_BeginEvent)
DEFINE_D3D9_FORWARD(D3DPERF_EndEvent)
DEFINE_D3D9_FORWARD(D3DPERF_GetStatus)
DEFINE_D3D9_FORWARD(D3DPERF_QueryRepeatFrame)
DEFINE_D3D9_FORWARD(D3DPERF_SetMarker)
DEFINE_D3D9_FORWARD(D3DPERF_SetOptions)
DEFINE_D3D9_FORWARD(D3DPERF_SetRegion)
