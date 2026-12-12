#pragma once

#include <array>
#include <thread>

namespace m55 {
inline constexpr int kNumThreads = 4;

// The caller is one worker. All storage is allocated before starting any worker.
// If thread creation fails, finish the remaining stripes locally and join the rest.
template<class Work>
void parallel(const Work& work) {
    std::array<std::thread, kNumThreads - 1> threads;
    int started = 0;
    try {
        for (; started < kNumThreads - 1; ++started) {
            threads[started] = std::thread(work, started);
        }
    } catch (...) {
        // No joinable std::thread may unwind during resource exhaustion.
    }
    for (int i = started; i < kNumThreads; ++i) work(i);
    for (int i = 0; i < started; ++i) threads[i].join();
}
} // namespace m55
