#include "auto_login.h"

#include "../log.h"

#include <cstdint>
#include <cstring>
#include <utility>

namespace {

// Verified fixed virtual addresses and struct offsets for legacy US CA.exe
// (ImageBase=0x00400000, SizeOfImage=0x00795000, non-ASLR).
constexpr std::uintptr_t kExpectedImageBase = 0x00400000u;
constexpr DWORD kMinSizeOfImage = 0x00594000u;

constexpr std::uintptr_t kStageMgrPtrAddr = 0x00993CCCu;
constexpr std::size_t kCurrentStageOffset = 184u;

// CLoginStage multiple-inheritance vtables (verified in sub_6215B0 / sub_620D49):
//   +0x00 -> 0x008B3564 (primary, stored at stageMgr + 184)
//   +0xB4 -> 0x008B3550
//   +0xC4 -> 0x008B3548
constexpr DWORD kLoginStageVtable = 0x008B3564u;
constexpr std::size_t kVtableOnCommandOffset = 128u;   // +0x80
constexpr DWORD kExpectedOnCommand = 0x006245ECu;
constexpr std::size_t kVtableValidateOffset = 156u;    // +0x9C
constexpr DWORD kExpectedValidate = 0x00621283u;
constexpr std::size_t kVtableOnEnterOffset = 168u;     // +0xA8
constexpr DWORD kExpectedOnEnter = 0x00625785u;

constexpr std::uintptr_t kValidateLoginAddr = 0x00621283u;
constexpr std::uintptr_t kSubmitLoginAddr = 0x0062389Au;

constexpr std::size_t kTwoPlayerModeOffset = 368u;
constexpr std::size_t kIdEditOffset = 3064u;
constexpr std::size_t kPwEditOffset = 3096u;
constexpr std::size_t kInitBusyOffset = 6076u;
constexpr std::size_t kPassportAutoLoginOffset = 6088u;

constexpr std::size_t kEditVtblSetTextIndex = 192u / sizeof(void*);
constexpr std::size_t kEditVtblClearIndex = 200u / sizeof(void*);
constexpr std::size_t kEditVtblCommitIndex = 212u / sizeof(void*);

constexpr BYTE kValidatePrologue[] = {
    0x56, 0x8B, 0xF1, 0x8D, 0x8E, 0xF4, 0x0B,
    0x00, 0x00, 0xE8, 0x07, 0xFA, 0xE5, 0xFF,
};
constexpr BYTE kSubmitPrologue[] = {
    0x56, 0x8B, 0xF1, 0x6A, 0x00, 0x8D, 0x8E, 0x94,
    0x03, 0x00, 0x00, 0xE8, 0x4C, 0xAA, 0x17, 0x00,
};

constexpr char kDummyPassword[] = "123456";
constexpr int kRequiredReadyFrames = 3;
constexpr UINT kWmAutoLogin = WM_APP + 0x42u;
constexpr WPARAM kAutoLoginMagic = 0x43414C47u;  // 'CALG'

struct StageProbe {
    BYTE* stage = nullptr;
    DWORD vtable = 0;
    DWORD reason = 0;  // 0=ready, 1=noMgr, 2=noStage, 3=otherVtbl, 4=flagsBusy, 5=noEdits
    DWORD passport = 0;
    DWORD initBusy = 0;
    DWORD twoPlayer = 0;
    bool hasIdEdit = false;
    bool hasPwEdit = false;
};

bool VerifyClientSignature() {
    HMODULE exe = GetModuleHandleW(nullptr);
    if (!exe || reinterpret_cast<std::uintptr_t>(exe) != kExpectedImageBase) {
        return false;
    }

    const auto* base = reinterpret_cast<const BYTE*>(exe);
    const auto* dos = reinterpret_cast<const IMAGE_DOS_HEADER*>(base);
    if (dos->e_magic != IMAGE_DOS_SIGNATURE || dos->e_lfanew <= 0) {
        return false;
    }

    const auto* nt = reinterpret_cast<const IMAGE_NT_HEADERS32*>(base + dos->e_lfanew);
    if (nt->Signature != IMAGE_NT_SIGNATURE ||
        nt->OptionalHeader.Magic != IMAGE_NT_OPTIONAL_HDR32_MAGIC ||
        nt->OptionalHeader.SizeOfImage < kMinSizeOfImage) {
        return false;
    }

    if (std::memcmp(reinterpret_cast<const void*>(kValidateLoginAddr),
                    kValidatePrologue,
                    sizeof(kValidatePrologue)) != 0) {
        return false;
    }
    if (std::memcmp(reinterpret_cast<const void*>(kSubmitLoginAddr),
                    kSubmitPrologue,
                    sizeof(kSubmitPrologue)) != 0) {
        return false;
    }

    const DWORD onCommand = *reinterpret_cast<const DWORD*>(kLoginStageVtable + kVtableOnCommandOffset);
    const DWORD validate = *reinterpret_cast<const DWORD*>(kLoginStageVtable + kVtableValidateOffset);
    const DWORD onEnter = *reinterpret_cast<const DWORD*>(kLoginStageVtable + kVtableOnEnterOffset);
    return onCommand == kExpectedOnCommand &&
           validate == kExpectedValidate &&
           onEnter == kExpectedOnEnter;
}

StageProbe ProbeLoginStage() {
    StageProbe p{};
    BYTE* stageMgr = *reinterpret_cast<BYTE* const*>(kStageMgrPtrAddr);
    if (!stageMgr) {
        p.reason = 1;
        return p;
    }
    BYTE* stage = *reinterpret_cast<BYTE* const*>(stageMgr + kCurrentStageOffset);
    if (!stage) {
        p.reason = 2;
        return p;
    }
    p.vtable = *reinterpret_cast<const DWORD*>(stage);
    if (p.vtable != kLoginStageVtable) {
        p.reason = 3;
        return p;
    }

    p.passport = *reinterpret_cast<const DWORD*>(stage + kPassportAutoLoginOffset);
    p.initBusy = *reinterpret_cast<const DWORD*>(stage + kInitBusyOffset);
    p.twoPlayer = *reinterpret_cast<const DWORD*>(stage + kTwoPlayerModeOffset);
    if (p.passport != 0 || p.initBusy != 0 || p.twoPlayer != 0) {
        p.reason = 4;
        return p;
    }

    p.hasIdEdit = *reinterpret_cast<void* const*>(stage + kIdEditOffset) != nullptr;
    p.hasPwEdit = *reinterpret_cast<void* const*>(stage + kPwEditOffset) != nullptr;
    if (!p.hasIdEdit || !p.hasPwEdit) {
        p.reason = 5;
        return p;
    }

    p.stage = stage;
    p.reason = 0;
    return p;
}

std::uint64_t MakeWaitSignature(const StageProbe& p) {
    const std::uint64_t flags =
        (p.passport != 0 ? 1ull : 0ull) |
        (p.initBusy != 0 ? 2ull : 0ull) |
        (p.twoPlayer != 0 ? 4ull : 0ull) |
        (p.hasIdEdit ? 8ull : 0ull) |
        (p.hasPwEdit ? 16ull : 0ull);
    return (static_cast<std::uint64_t>(p.reason) << 40) |
           (flags << 32) |
           static_cast<std::uint64_t>(p.vtable);
}

void SetEditText(void* edit, const char* text) {
    void** vtbl = *reinterpret_cast<void***>(edit);
    if (!vtbl) {
        return;
    }
    using ClearFn = void(__thiscall*)(void*);
    using SetTextFn = void(__thiscall*)(void*, const char*, int);
    using CommitFn = void(__thiscall*)(void*);

    reinterpret_cast<ClearFn>(vtbl[kEditVtblClearIndex])(edit);
    reinterpret_cast<SetTextFn>(vtbl[kEditVtblSetTextIndex])(edit, text, 1);
    reinterpret_cast<CommitFn>(vtbl[kEditVtblCommitIndex])(edit);
}

}  // namespace

AutoLoginFeature::AutoLoginFeature(std::string account) : account_(std::move(account)) {}

void AutoLoginFeature::OnAttach() {
    if (account_.empty()) {
        return;
    }
    signatureOk_ = VerifyClientSignature();
    if (signatureOk_) {
        logger::Write("AutoLogin armed (account='%s')", account_.c_str());
    } else {
        logger::Write("AutoLogin disabled: host binary does not match expected CA.exe signature");
    }
}

void AutoLoginFeature::OnCreateDeviceAfter(IDirect3DDevice9* /*realDevice*/,
                                           HWND targetHwnd,
                                           const D3DPRESENT_PARAMETERS& /*origPP*/,
                                           const D3DPRESENT_PARAMETERS& /*modPP*/,
                                           HRESULT hr) {
    if (SUCCEEDED(hr) && targetHwnd != nullptr) {
        activeHwnd_ = targetHwnd;
    }
}

void AutoLoginFeature::OnDeviceDestroy(IDirect3DDevice9* /*realDevice*/) {
    activeHwnd_ = nullptr;
    readyFrames_ = 0;
    if (!done_) {
        posted_ = false;
    }
}

void AutoLoginFeature::OnResetAfter(IDirect3DDevice9* /*realDevice*/,
                                    HWND targetHwnd,
                                    const D3DPRESENT_PARAMETERS& /*origPP*/,
                                    const D3DPRESENT_PARAMETERS& /*modPP*/,
                                    HRESULT hr) {
    if (SUCCEEDED(hr) && targetHwnd != nullptr) {
        activeHwnd_ = targetHwnd;
    }
}

void AutoLoginFeature::OnPresentAfter(IDirect3DDevice9* /*realDevice*/, HRESULT hr) {
    if (!SUCCEEDED(hr) || !signatureOk_ || done_ || posted_ || !activeHwnd_) {
        return;
    }

    const StageProbe probe = ProbeLoginStage();
    if (probe.stage == nullptr) {
        readyFrames_ = 0;
        const std::uint64_t sig = MakeWaitSignature(probe);
        if (sig != lastWaitSig_) {
            lastWaitSig_ = sig;
            logger::Write(
                "AutoLogin waiting (reason=%lu, vtbl=0x%08lX, passport=%lu, busy=%lu, twoPlayer=%lu, idEdit=%d, pwEdit=%d)",
                static_cast<unsigned long>(probe.reason),
                static_cast<unsigned long>(probe.vtable),
                static_cast<unsigned long>(probe.passport),
                static_cast<unsigned long>(probe.initBusy),
                static_cast<unsigned long>(probe.twoPlayer),
                probe.hasIdEdit ? 1 : 0,
                probe.hasPwEdit ? 1 : 0);
        }
        return;
    }

    if (++readyFrames_ < kRequiredReadyFrames) {
        return;
    }

    // Dispatch submission on the Win32 message pump rather than inside Present.
    if (PostMessageA(activeHwnd_, kWmAutoLogin, kAutoLoginMagic, 0) != 0) {
        posted_ = true;
        logger::Write("AutoLogin posted trigger message to hwnd=%p", static_cast<void*>(activeHwnd_));
    }
}

bool AutoLoginFeature::OnWndProc(HWND /*hwnd*/,
                                 UINT& msg,
                                 WPARAM& wParam,
                                 LPARAM& lParam,
                                 LRESULT& outResult) {
    if (msg != kWmAutoLogin || wParam != kAutoLoginMagic || lParam != 0) {
        return false;
    }

    outResult = 0;
    if (done_) {
        return true;
    }
    done_ = true;

    const StageProbe probe = ProbeLoginStage();
    if (!probe.stage) {
        logger::Write("AutoLogin skipped: login stage no longer ready (reason=%lu, vtbl=0x%08lX)",
                      static_cast<unsigned long>(probe.reason),
                      static_cast<unsigned long>(probe.vtable));
        return true;
    }

    void* idEdit = *reinterpret_cast<void* const*>(probe.stage + kIdEditOffset);
    void* pwEdit = *reinterpret_cast<void* const*>(probe.stage + kPwEditOffset);
    SetEditText(idEdit, account_.c_str());
    SetEditText(pwEdit, kDummyPassword);

    using ValidateFn = bool(__thiscall*)(void*);
    using SubmitFn = void(__thiscall*)(void*);
    if (!reinterpret_cast<ValidateFn>(kValidateLoginAddr)(probe.stage)) {
        logger::Write("AutoLogin filled fields without submitting: account '%s' failed client validation",
                      account_.c_str());
        return true;
    }

    logger::Write("AutoLogin submitting account '%s'", account_.c_str());
    reinterpret_cast<SubmitFn>(kSubmitLoginAddr)(probe.stage);
    return true;
}
