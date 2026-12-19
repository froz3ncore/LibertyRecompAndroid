#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <vector>

namespace rex::graphics::gta4_native {

// Bounded ring buffer capturing the most recent frame hitches for stutter
// diagnostics without heap allocation in the per-frame hot path.
struct FrameHitchRecord {
  uint64_t frame = 0;
  double interval_ms = 0.0;
  double gpu_ms = 0.0;
  double texture_prepare_ms = 0.0;
  double record_ms = 0.0;
  double submit_ms = 0.0;
  double publish_ms = 0.0;
  double pipeline_compile_ms = 0.0;
  double pipeline_wait_ms = 0.0;
  uint32_t pipeline_creates = 0;
};

class FrameHitchRing {
 public:
  static constexpr size_t kCapacity = 16;

  bool Record(const FrameHitchRecord& record, double threshold_ms) {
    if (threshold_ms <= 0.0 || record.interval_ms < threshold_ms) {
      return false;
    }
    entries_[total_count_ % kCapacity] = record;
    ++total_count_;
    if (record.interval_ms > max_interval_ms_) {
      max_interval_ms_ = record.interval_ms;
    }
    return true;
  }

  size_t Size() const { return total_count_ < kCapacity ? static_cast<size_t>(total_count_) : kCapacity; }
  uint64_t TotalCount() const { return total_count_; }
  double MaxIntervalMs() const { return max_interval_ms_; }

  std::vector<FrameHitchRecord> SnapshotChronological() const {
    const size_t count = Size();
    std::vector<FrameHitchRecord> out;
    out.reserve(count);
    const uint64_t start = total_count_ > kCapacity ? (total_count_ - kCapacity) : 0;
    for (size_t i = 0; i < count; ++i) {
      out.push_back(entries_[(start + i) % kCapacity]);
    }
    return out;
  }

  void Reset() {
    total_count_ = 0;
    max_interval_ms_ = 0.0;
    entries_.fill(FrameHitchRecord{});
  }

 private:
  std::array<FrameHitchRecord, kCapacity> entries_{};
  uint64_t total_count_ = 0;
  double max_interval_ms_ = 0.0;
};

}  // namespace rex::graphics::gta4_native
