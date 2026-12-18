#include "config.h"
#include "d3d9_proxy.h"
#include "feature.h"
#include "features/auto_login.h"
#include "features/integer_scale.h"
#include "features/skip_intro.h"
#include "log.h"

#include <windows.h>
#include <memory>

namespace {

void RegisterFeatures() {
    const ProxyConfig& cfg = config::Get();
    auto& registry = FeatureRegistry::Instance();

    if (cfg.skipIntro) {
        registry.Register(std::make_unique<SkipIntroFeature>());
    }
    if (!cfg.autoLoginAccount.empty()) {
        registry.Register(std::make_unique<AutoLoginFeature>(cfg.autoLoginAccount));
    }
    if (cfg.integerScale && cfg.scale > 1) {
        registry.Register(std::make_unique<IntegerScaleFeature>(cfg.scale, cfg.dpiAware, cfg.centerWindow));
    }

    // Register future features here.
}

}  // namespace

BOOL WINAPI DllMain(HINSTANCE hinstDLL, DWORD fdwReason, LPVOID lpReserved) {
    switch (fdwReason) {
        case DLL_PROCESS_ATTACH: {
            DisableThreadLibraryCalls(hinstDLL);
            config::Init(hinstDLL);
            const ProxyConfig& cfg = config::Get();
            logger::Init(cfg.enabled && cfg.log);

            if (cfg.enabled) {
                logger::Write(
                    "ca_proxy attached (SkipIntro=%d, AutoLogin=%s, Scale=%dx, IntegerScale=%d, DpiAware=%d, CenterWindow=%d)",
                    cfg.skipIntro ? 1 : 0,
                    cfg.autoLoginAccount.empty() ? "<off>" : cfg.autoLoginAccount.c_str(),
                    cfg.scale,
                    cfg.integerScale ? 1 : 0,
                    cfg.dpiAware ? 1 : 0,
                    cfg.centerWindow ? 1 : 0);
                RegisterFeatures();
                for (const auto& f : FeatureRegistry::Instance().All()) {
                    f->OnAttach();
                }
            }
            break;
        }
        case DLL_PROCESS_DETACH: {
            // Skip risky COM teardown when the process itself is exiting.
            if (lpReserved == nullptr) {
                for (const auto& f : FeatureRegistry::Instance().All()) {
                    f->OnDetach();
                }
                FeatureRegistry::Instance().Clear();
                d3d9_proxy::Shutdown();
            }
            logger::Shutdown();
            break;
        }
        default:
            break;
    }
    return TRUE;
}
