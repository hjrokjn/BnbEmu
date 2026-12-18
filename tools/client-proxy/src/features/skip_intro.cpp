#include "skip_intro.h"
#include "../iat.h"
#include "../log.h"

void* WINAPI SkipIntroFeature::HookBinkOpen(const char* fileName, DWORD /*flags*/) {
    logger::Write("SkipIntro: skipped BinkOpen(\"%s\")", fileName ? fileName : "");
    return nullptr;
}

void SkipIntroFeature::OnAttach() {
    HMODULE exe = GetModuleHandleW(nullptr);
    if (iat::Patch(exe, "binkw32.dll", "_BinkOpen@8", reinterpret_cast<void*>(&HookBinkOpen),
                   &patchedSlot_, &originalFn_)) {
        logger::Write("SkipIntro: patched binkw32.dll!_BinkOpen@8 at slot=%p", patchedSlot_);
    } else {
        logger::Write("SkipIntro: binkw32.dll!_BinkOpen@8 import not found");
    }
}

void SkipIntroFeature::OnDetach() {
    if (patchedSlot_ && originalFn_) {
        iat::Restore(patchedSlot_, originalFn_);
        patchedSlot_ = nullptr;
        originalFn_ = nullptr;
    }
}
