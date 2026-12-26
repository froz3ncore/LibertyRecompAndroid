#pragma once

#include <algorithm>
#include <cstdint>

namespace rex::audio {

// Adaptive post-underrun rebuffer controller.
// Each Xbox 360 audio block is 256 samples at 48 kHz (~5.333 ms).
// When playback runs dry, instead of resuming on the very first single block
// (which can oscillate into rapid click/buzz underruns), the policy holds
// silence until a small recovery cushion accumulates (default 2..6 blocks,
// ~10.7..32.0 ms). Repeated underruns expand the cushion toward max_blocks;
// sustained clean playback decays it back down toward min_blocks.
class AudioRebufferPolicy {
 public:
  struct Config {
    uint32_t min_blocks = 2;              // ~10.7 ms
    uint32_t max_blocks = 6;              // ~32.0 ms
    uint32_t max_wait_blocks = 6;         // ~32 ms even when SDL requests a large batch
    uint32_t clean_blocks_to_decay = 512;
  };

  explicit AudioRebufferPolicy(uint32_t max_queue_blocks = 32)
      : AudioRebufferPolicy(max_queue_blocks, Config{}) {}
  AudioRebufferPolicy(uint32_t max_queue_blocks, Config config)
      : max_queue_blocks_(std::max<uint32_t>(1, max_queue_blocks)), config_(config) {
    ClampConfig();
    target_blocks_ = config_.min_blocks;
  }

  void Reset() {
    rebuffering_ = false;
    recent_underrun_ = false;
    waited_blocks_ = 0;
    clean_blocks_ = 0;
    target_blocks_ = config_.min_blocks;
  }

  void OnUnderrun(uint32_t silent_blocks = 1) {
    clean_blocks_ = 0;
    if (!rebuffering_) {
      rebuffering_ = true;
      waited_blocks_ = 0;
      ++underrun_events_;
      if (recent_underrun_) {
        target_blocks_ = std::min(config_.max_blocks, target_blocks_ + 1);
      }
      recent_underrun_ = true;
    }
    waited_blocks_ = std::min(config_.max_wait_blocks, waited_blocks_ + silent_blocks);
  }

  // Empty queues already emit silence. Limit only the extra silence inserted
  // while real audio is waiting, so a large platform callback cannot extend it.
  uint32_t RecoverySilenceBlocks(uint32_t queued_blocks, uint32_t requested_blocks) {
    if (!rebuffering_) {
      return 0;
    }
    if (queued_blocks >= target_blocks_ || waited_blocks_ >= config_.max_wait_blocks) {
      rebuffering_ = false;
      waited_blocks_ = 0;
      return 0;
    }
    const uint32_t silence = std::min(requested_blocks, config_.max_wait_blocks - waited_blocks_);
    waited_blocks_ += silence;
    return silence;
  }

  // Called after a non-silent playback callback completes.
  void OnPlaybackBlocks(uint32_t blocks_played) {
    clean_blocks_ += blocks_played;
    if (clean_blocks_ >= config_.clean_blocks_to_decay) {
      clean_blocks_ = 0;
      if (target_blocks_ > config_.min_blocks) {
        --target_blocks_;
      } else {
        recent_underrun_ = false;
      }
    }
  }

  bool rebuffering() const { return rebuffering_; }
  uint32_t target_blocks() const { return target_blocks_; }
  uint32_t min_blocks() const { return config_.min_blocks; }
  uint32_t max_blocks() const { return config_.max_blocks; }
  uint64_t underrun_events() const { return underrun_events_; }

 private:
  void ClampConfig() {
    const uint32_t ceiling = std::max<uint32_t>(1, max_queue_blocks_ / 2);
    config_.max_blocks = std::clamp<uint32_t>(config_.max_blocks, 1, ceiling);
    config_.min_blocks = std::clamp<uint32_t>(config_.min_blocks, 1, config_.max_blocks);
    config_.max_wait_blocks = std::max<uint32_t>(1, config_.max_wait_blocks);
    config_.clean_blocks_to_decay = std::max<uint32_t>(1, config_.clean_blocks_to_decay);
  }

  uint32_t max_queue_blocks_ = 32;
  Config config_{};
  bool rebuffering_ = false;
  bool recent_underrun_ = false;
  uint32_t target_blocks_ = 2;
  uint32_t waited_blocks_ = 0;
  uint32_t clean_blocks_ = 0;
  uint64_t underrun_events_ = 0;
};

}  // namespace rex::audio
