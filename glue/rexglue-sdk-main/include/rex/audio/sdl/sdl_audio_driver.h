/**
 ******************************************************************************
 * Xenia : Xbox 360 Emulator Research Project                                 *
 ******************************************************************************
 * Copyright 2020 Ben Vanik. All rights reserved.                             *
 * Released under the BSD license - see LICENSE in the root for more details. *
 ******************************************************************************
 *
 * @modified    Tom Clay, 2026 - Adapted for ReXGlue runtime
 */

#pragma once

#include <array>
#include <chrono>
#include <mutex>
#include <queue>
#include <stack>
#include <vector>

#include <rex/audio/audio_driver.h>
#include <rex/audio/audio_rebuffer_policy.h>
#include <rex/audio/sdl/aaudio_diagnostics.h>
#include <rex/thread.h>

#include <SDL3/SDL.h>

namespace rex::audio::sdl {

class SDLAudioDriver : public AudioDriver {
 public:
  SDLAudioDriver(memory::Memory* memory, rex::thread::Semaphore* semaphore,
                 uint32_t prebuffer_blocks = 12, uint32_t max_queue_blocks = 32);
  ~SDLAudioDriver() override;

  bool Initialize();
  void SubmitFrame(uint32_t frame_ptr) override;
  void Pause() override;
  void Resume() override;
  void Flush() override;
  void Shutdown();

 protected:
  static void SDLCallback(void* userdata, SDL_AudioStream* stream, int additional_amount,
                          int total_amount);
  void FlushQueuedFrames();

  rex::thread::Semaphore* semaphore_ = nullptr;

  SDL_AudioStream* sdl_stream_ = nullptr;
  bool sdl_initialized_ = false;
  bool silent_fallback_ = false;
  uint8_t sdl_device_channels_ = 0;

  static const uint32_t frame_frequency_ = 48000;
  static const uint32_t frame_channels_ = 6;
  static const uint32_t channel_samples_ = 256;
  static const uint32_t frame_samples_ = frame_channels_ * channel_samples_;
  static const uint32_t frame_size_ = sizeof(float) * frame_samples_;
  static const uint32_t silent_frame_duration_microseconds_ = 5333;
  static constexpr uint32_t kMaxBatchBlocks = 32;

  uint32_t prebuffer_blocks_ = 12;
  bool stream_started_ = false;
  bool has_first_submit_ = false;
  std::chrono::steady_clock::time_point first_submit_time_{};
  bool underrun_active_ = false;
  AudioRebufferPolicy rebuffer_policy_;
  std::array<float, frame_channels_> last_samples_ = {};
  std::vector<float> callback_scratch_;

  std::queue<float*> frames_queued_ = {};
  std::stack<float*> frames_unused_ = {};
  std::mutex frames_mutex_ = {};
  uint32_t guest_zero_frames_ = 0;
  std::chrono::steady_clock::time_point last_submit_{};
  std::chrono::microseconds max_producer_gap_{};
  uint32_t producer_gap_samples_ = 0;
  uint32_t empty_blocks_ = 0;
  uint32_t refill_blocks_ = 0;
  uint32_t played_blocks_ = 0;
  uint32_t submit_errors_ = 0;
  uint32_t credit_release_max_ = 0;
  RexSdlAAudioDiagnostics* aaudio_diagnostics_ = nullptr;
  uint32_t last_output_underruns_ = 0;
  uint32_t last_output_missed_frames_ = 0;
  std::chrono::steady_clock::time_point next_report_{};
};

}  // namespace rex::audio::sdl
