#pragma once

#include <algorithm>
#include <array>
#include <bit>
#include <cstddef>
#include <cstdint>

namespace rex::graphics::gta4_native {

// Adapted from the bounded recorder lookahead in XHYN IV Test12. Bit reversal
// visits the first draw region early while spreading the rest across the frame.
class NativePipelineLookahead {
 public:
  static constexpr size_t kMaxProbes = 256;
  static constexpr size_t kMaxAttempts = 8;

  struct Result {
    size_t attempted = 0;
    size_t ready = 0;
  };

  template <typename ShouldStop, typename Probe, typename Prepare>
  Result PrepareFrame(size_t command_count, ShouldStop should_stop, Probe probe, Prepare prepare) {
    Result result;
    if (!command_count) return result;
    const size_t probe_count = std::bit_ceil(std::min(command_count, kMaxProbes));
    const auto probe_bits = std::bit_width(probe_count) - 1;
    std::array<uint64_t, kMaxAttempts> attempted{};
    for (size_t visit = 0; visit < probe_count && result.attempted < attempted.size(); ++visit) {
      if (should_stop()) break;
      size_t reversed = 0;
      for (int bit = 0; bit < probe_bits; ++bit) {
        reversed = (reversed << 1) | ((visit >> bit) & 1);
      }
      const size_t index = command_count <= kMaxProbes
          ? reversed
          : (command_count / kMaxProbes) * reversed +
                ((command_count % kMaxProbes) * reversed) / kMaxProbes;
      if (index >= command_count) continue;
      const uint64_t signature = probe(index);
      const auto end = attempted.begin() + result.attempted;
      if (!signature || ready_[signature % ready_.size()] == signature ||
          std::find(attempted.begin(), end, signature) != end) {
        continue;
      }
      if (should_stop()) break;
      attempted[result.attempted++] = signature;
      // A queued job is eligible on later frames. Remember only an exact
      // ready pipeline, and use signatures solely to skip speculative work.
      if (prepare(index)) {
        ready_[signature % ready_.size()] = signature;
        ++result.ready;
      }
    }
    return result;
  }

 private:
  std::array<uint64_t, 2048> ready_{};
};

}  // namespace rex::graphics::gta4_native
