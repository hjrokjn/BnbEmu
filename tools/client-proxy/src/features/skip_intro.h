#pragma once

#include "../feature.h"

class SkipIntroFeature final : public IFeature {
public:
    const char* Name() const override { return "SkipIntro"; }

    void OnAttach() override;
    void OnDetach() override;

private:
    static void* WINAPI HookBinkOpen(const char* fileName, DWORD flags);

    void** patchedSlot_ = nullptr;
    void* originalFn_ = nullptr;
};
