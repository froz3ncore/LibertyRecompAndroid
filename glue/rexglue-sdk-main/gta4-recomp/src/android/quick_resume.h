#pragma once

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <mutex>

namespace gta4::quick_resume {

// Stop only the title's frame producer. Android lifecycle callbacks never wait
// for the title, the SDL event pump, or the GPU. A generation owns one stop,
// including its eligibility check, so a rapid Home/return/Home cannot reuse it.
class Gate {
 public:
  enum class Stage { kRunning, kRequested, kChecking, kReady, kParked, kSkipped };
  using Clock = std::chrono::steady_clock;

  Stage stage() const { return stage_.load(std::memory_order_acquire); }

  void Background() {
    std::lock_guard lock(mutex_);
    if (stage() != Stage::kRunning) return;
    ++generation_;
    deadline_ = Clock::now() + std::chrono::seconds(2);
    stage_ = Stage::kRequested;
  }

  void Release() {
    {
      std::lock_guard lock(mutex_);
      stage_ = Stage::kRunning;
    }
    wake_.notify_all();
  }

  uint64_t BeginCheck() {
    if (stage() != Stage::kRequested) return 0;
    std::lock_guard lock(mutex_);
    if (stage() != Stage::kRequested) return 0;
    stage_ = Stage::kChecking;
    return generation_;
  }

  bool CompleteCheck(uint64_t generation, bool allowed) {
    std::lock_guard lock(mutex_);
    if (stage() != Stage::kChecking || generation != generation_) return false;
    stage_ = allowed && Clock::now() < deadline_ ? Stage::kReady : Stage::kSkipped;
    return stage() == Stage::kReady;
  }

  // Call only at the first frame-slot query, before reading any result.
  // Never wait in a script callback, JNI, or while owning a save/renderer lock.
  template <typename OnPark>
  bool Park(OnPark on_park) {
    if (stage() != Stage::kReady) return false;
    std::unique_lock lock(mutex_);
    if (stage() != Stage::kReady) return false;
    if (Clock::now() >= deadline_) {
      stage_ = Stage::kSkipped;
      return false;
    }
    const auto generation = generation_;
    stage_ = Stage::kParked;
    lock.unlock();
    on_park();
    lock.lock();
    wake_.wait(lock, [&] { return generation_ != generation || stage() != Stage::kParked; });
    return true;
  }

 private:
  std::atomic<Stage> stage_{Stage::kRunning};
  std::mutex mutex_;
  std::condition_variable wake_;
  uint64_t generation_ = 0;
  Clock::time_point deadline_{};
};

inline Gate gate;
}  // namespace gta4::quick_resume
