#include "log.h"
#include "config.h"

#include <windows.h>
#include <cstdarg>
#include <cstdio>
#include <string>

namespace logger {

namespace {

bool g_enabled = false;
HANDLE g_file = INVALID_HANDLE_VALUE;
CRITICAL_SECTION g_lock{};
bool g_lockInit = false;

void EnsureFileOpen() {
    if (!g_enabled || g_file != INVALID_HANDLE_VALUE) {
        return;
    }
    std::wstring path = config::GetModuleDir() + L"\\ca_proxy.log";
    g_file = CreateFileW(
        path.c_str(),
        GENERIC_WRITE,
        FILE_SHARE_READ,
        nullptr,
        CREATE_ALWAYS,
        FILE_ATTRIBUTE_NORMAL,
        nullptr);
}

}  // namespace

void Init(bool enabled) {
    if (!g_lockInit) {
        InitializeCriticalSection(&g_lock);
        g_lockInit = true;
    }
    g_enabled = enabled;
}

void Shutdown() {
    if (!g_lockInit) {
        return;
    }
    EnterCriticalSection(&g_lock);
    if (g_file != INVALID_HANDLE_VALUE) {
        CloseHandle(g_file);
        g_file = INVALID_HANDLE_VALUE;
    }
    g_enabled = false;
    LeaveCriticalSection(&g_lock);
}

void Write(const char* fmt, ...) {
    if (!g_enabled || !g_lockInit) {
        return;
    }

    char body[1024]{};
    va_list args;
    va_start(args, fmt);
    vsnprintf_s(body, sizeof(body), _TRUNCATE, fmt, args);
    va_end(args);

    SYSTEMTIME st{};
    GetLocalTime(&st);

    char line[1152]{};
    int len = sprintf_s(
        line,
        sizeof(line),
        "[%02u:%02u:%02u.%03u][%lu] %s\r\n",
        st.wHour,
        st.wMinute,
        st.wSecond,
        st.wMilliseconds,
        GetCurrentThreadId(),
        body);
    if (len <= 0) {
        return;
    }

    OutputDebugStringA(line);

    EnterCriticalSection(&g_lock);
    EnsureFileOpen();
    if (g_file != INVALID_HANDLE_VALUE) {
        DWORD written = 0;
        WriteFile(g_file, line, static_cast<DWORD>(len), &written, nullptr);
    }
    LeaveCriticalSection(&g_lock);
}

}  // namespace logger
