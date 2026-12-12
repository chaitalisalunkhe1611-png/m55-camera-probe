#pragma once
// Host-only log sink, never on the NDK include path.
constexpr int ANDROID_LOG_INFO = 4;
inline int __android_log_print(int, const char*, const char*, ...) { return 0; }
