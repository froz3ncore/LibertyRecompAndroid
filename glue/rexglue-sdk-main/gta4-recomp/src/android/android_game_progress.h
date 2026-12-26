#pragma once

#include <array>
#include <atomic>
#include <cstddef>
#include <cstdint>

namespace gta4::android_progress {

enum class Stage { kPrepare, kBlockingPrepare, kStop, kTvBind, kCount };

struct Activity {
  std::atomic<uint32_t> entered{0};
  std::atomic<uint32_t> returned{0};
};

inline std::array<Activity, static_cast<std::size_t>(Stage::kCount)> stages;
inline std::atomic<uint32_t> guest_presents{0};
inline std::atomic<uint64_t> input_snapshot{0};

// The watchdog samples these counters without taking a game thread's locks.
class Scope {
 public:
  explicit Scope(Stage stage) : activity_(stages[static_cast<std::size_t>(stage)]) {
    activity_.entered.fetch_add(1, std::memory_order_relaxed);
  }
  ~Scope() { activity_.returned.fetch_add(1, std::memory_order_release); }
  Scope(const Scope&) = delete;
  Scope& operator=(const Scope&) = delete;

 private:
  Activity& activity_;
};

}  // namespace gta4::android_progress
