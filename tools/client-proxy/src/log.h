#pragma once

namespace logger {

void Init(bool enabled);
void Shutdown();
void Write(const char* fmt, ...);

}  // namespace logger
