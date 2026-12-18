#include "config.h"

#include <algorithm>
#include <vector>

namespace config {

namespace {

ProxyConfig g_config{};
std::wstring g_moduleDir;
std::wstring g_iniPath;

std::wstring QueryModuleDir(HMODULE mod) {
    std::vector<wchar_t> buf(MAX_PATH);
    for (;;) {
        DWORD len = GetModuleFileNameW(mod, buf.data(), static_cast<DWORD>(buf.size()));
        if (len == 0) {
            return L".";
        }
        if (len < buf.size() - 1) {
            std::wstring full(buf.data(), len);
            size_t slash = full.find_last_of(L"\\/");
            return (slash == std::wstring::npos) ? L"." : full.substr(0, slash);
        }
        buf.resize(buf.size() * 2);
    }
}

std::string TrimAndToAnsi(const std::wstring& value) {
    const wchar_t* ws = L" \t\r\n";
    size_t start = value.find_first_not_of(ws);
    if (start == std::wstring::npos) {
        return {};
    }
    size_t end = value.find_last_not_of(ws);
    std::wstring trimmed = value.substr(start, end - start + 1);

    int needed = WideCharToMultiByte(CP_ACP,
                                     0,
                                     trimmed.data(),
                                     static_cast<int>(trimmed.size()),
                                     nullptr,
                                     0,
                                     nullptr,
                                     nullptr);
    if (needed <= 0) {
        return {};
    }
    std::string out(static_cast<size_t>(needed), '\0');
    WideCharToMultiByte(CP_ACP,
                        0,
                        trimmed.data(),
                        static_cast<int>(trimmed.size()),
                        out.data(),
                        needed,
                        nullptr,
                        nullptr);
    return out;
}

}  // namespace

void Init(HMODULE selfModule) {
    g_moduleDir = QueryModuleDir(selfModule);
    g_iniPath = g_moduleDir + L"\\ca_proxy.ini";

    g_config = ProxyConfig{};
    g_config.enabled = ReadBool(L"General", L"Enabled", true);
    g_config.skipIntro = ReadBool(L"General", L"SkipIntro", true);
    g_config.autoLoginAccount = TrimAndToAnsi(ReadString(L"General", L"AutoLoginAccount", L""));
    g_config.integerScale = ReadBool(L"Display", L"IntegerScale", true);
    g_config.scale = std::clamp(ReadInt(L"Display", L"Scale", 2), 1, 8);
    g_config.dpiAware = ReadBool(L"Display", L"DpiAware", true);
    g_config.centerWindow = ReadBool(L"Display", L"CenterWindow", true);
    g_config.log = ReadBool(L"Debug", L"Log", false);
}

const ProxyConfig& Get() {
    return g_config;
}

const std::wstring& GetModuleDir() {
    return g_moduleDir;
}

bool ReadBool(const wchar_t* section, const wchar_t* key, bool defaultValue) {
    return GetPrivateProfileIntW(section, key, defaultValue ? 1 : 0, g_iniPath.c_str()) != 0;
}

int ReadInt(const wchar_t* section, const wchar_t* key, int defaultValue) {
    return static_cast<int>(GetPrivateProfileIntW(section, key, defaultValue, g_iniPath.c_str()));
}

std::wstring ReadString(const wchar_t* section, const wchar_t* key, const wchar_t* defaultValue) {
    wchar_t buf[512]{};
    GetPrivateProfileStringW(section, key, defaultValue ? defaultValue : L"", buf, _countof(buf), g_iniPath.c_str());
    return std::wstring(buf);
}

}  // namespace config
