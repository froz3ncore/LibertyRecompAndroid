#include <atomic>
#include <cassert>
#include <chrono>
#include <cstdio>
#include <functional>
#include <thread>
#include <vector>

#include "native_pipeline_compiler.h"

int main() {
  using Compiler = rex::graphics::gta4_native::NativePipelineCompiler<int, int, std::hash<int>>;

  // 1. Default 1-worker compatibility + single idle callback.
  {
    std::atomic<int> idle_calls{0};
    Compiler single(8, [&] { ++idle_calls; });
    assert(single.WorkerCount() == 1);
    for (int i = 0; i < 4; ++i) {
      assert(single.Enqueue(i, [i] { return i * 10; }));
    }
    single.WaitUntilIdle();
    assert(idle_calls.load() == 1);
    auto done = single.TakeCompleted();
    assert(done.size() == 4);
  }

  // 2. Multi-worker parallel execution (4 workers), deduplication, and single idle firing.
  {
    std::atomic<int> active{0};
    std::atomic<int> max_active{0};
    std::atomic<int> idle_calls{0};
    Compiler pool(32, [&] { ++idle_calls; }, 4);
    assert(pool.WorkerCount() == 4);

    for (int i = 1; i <= 12; ++i) {
      assert(pool.Enqueue(i, [&, i] {
        const int cur = active.fetch_add(1) + 1;
        int prev = max_active.load();
        while (cur > prev && !max_active.compare_exchange_weak(prev, cur)) {
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(15));
        active.fetch_sub(1);
        return i * 3;
      }));
    }
    // Duplicate key must be deduplicated cleanly.
    assert(pool.Enqueue(1, [] { return -1; }));
    // Demanded take waits and returns exact result.
    auto r12 = pool.Take(12, true);
    assert(r12.has_value() && *r12 == 36);

    pool.WaitUntilIdle();
    assert(max_active.load() >= 2);
    assert(idle_calls.load() == 1);
    auto remaining = pool.TakeCompleted();
    assert(remaining.size() == 11);
    pool.Stop();
  }

  // 3. Worker count clamping (0 -> 1, 99 -> 8).
  {
    Compiler low(4, {}, 0);
    assert(low.WorkerCount() == 1);
    Compiler high(4, {}, 99);
    assert(high.WorkerCount() == 8);
  }

  std::puts("PASS pipeline compiler multi-worker pool, dedup, demand, idle and clamping");
  return 0;
}
