#pragma once

#include <windows.h>
#include <string>

struct ProxyConfig {
    // [General]
    bool enabled = true;
    bool skipIntro = true;
    std::string autoLoginAccount;

    // [Display]
    bool integerScale = true;
    int scale = 2;
    bool dpiAware = true;
    bool centerWindow = true;

    // [Debug]
    bool log = false;
};

namespace config {

void Init(HMODULE selfModule);
const ProxyConfig& Get();
const std::wstring& GetModuleDir();

// Helpers for future features reading extra sections from ca_proxy.ini.
bool ReadBool(const wchar_t* section, const wchar_t* key, bool defaultValue);
int ReadInt(const wchar_t* section, const wchar_t* key, int defaultValue);
std::wstring ReadString(const wchar_t* section, const wchar_t* key, const wchar_t* defaultValue);

}  // namespace config
