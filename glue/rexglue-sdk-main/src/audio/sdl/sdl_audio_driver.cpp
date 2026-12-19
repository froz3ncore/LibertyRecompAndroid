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

#include <algorithm>
#include <array>
#include <chrono>
#include <cstring>
#include <string>

#include <rex/assert.h>
#include <rex/audio/conversion.h>
#include <rex/audio/flags.h>
#include <rex/audio/sdl/sdl_audio_driver.h>
#include <rex/cvar.h>
#include <rex/dbg.h>
#include <rex/logging.h>
#include <rex/perf/counter.h>
#include <SDL3/SDL.h>

REXCVAR_DEFINE_BOOL(audio_mute, false, "Audio", "Mute audio output");
REXCVAR_DEFINE_BOOL(audio_low_latency, false, "Audio",
                    "Android: open AAudio in low-latency (MMAP) mode. Its buffer is a couple of "
                    "2 ms bursts, so any scheduling hiccup becomes a gap; the normal mode buffers "
                    "tens of milliseconds")
    .lifecycle(rex::cvar::Lifecycle::kRequiresRestart);

namespace rex::audio::sdl {

namespace {

struct SDLSubsystemResult {
  bool success = false;
  std::string error;
};

void SDLCALL InitializeAudioSubsystem(void* userdata) {
  auto* result = static_cast<SDLSubsystemResult*>(userdata);
  result->success = SDL_InitSubSystem(SDL_INIT_AUDIO);
  if (!result->success) {
    result->error = SDL_GetError();
  }
}

void SDLCALL ShutdownAudioSubsystem(void*) {
  SDL_QuitSubSystem(SDL_INIT_AUDIO);
}

}  // namespace

SDLAudioDriver::SDLAudioDriver(memory::Memory* memory, rex::thread::Semaphore* semaphore,
                               uint32_t prebuffer_blocks, uint32_t max_queue_blocks)
    : AudioDriver(memory),
      semaphore_(semaphore),
      prebuffer_blocks_(prebuffer_blocks),
      rebuffer_policy_(max_queue_blocks) {}

SDLAudioDriver::~SDLAudioDriver() {
  assert_true(frames_queued_.empty());
  assert_true(frames_unused_.empty());
}

bool SDLAudioDriver::Initialize() {
  // Prevent SDL from interfering with timer resolution (causes FPS drops)
  SDL_SetHintWithPriority(SDL_HINT_TIMER_RESOLUTION, "0", SDL_HINT_OVERRIDE);

  // Set audio category and game stream role for proper OS audio handling
  SDL_SetHint(SDL_HINT_AUDIO_CATEGORY, "playback");
  SDL_SetHint(SDL_HINT_AUDIO_DEVICE_STREAM_ROLE, "Game");
  const bool low_latency = REXCVAR_GET(audio_low_latency);
  SDL_SetHint(SDL_HINT_ANDROID_LOW_LATENCY_AUDIO, low_latency ? "1" : "0");
  if (!low_latency) {
    // Android Legacy AudioTrack bursts (e.g. 3844 frames / 80 ms on Qualcomm)
    // exceed SDL's default 3 * 960 = 2880 frame AAudio ring. Align to 16 Xbox
    // blocks (4096 frames / 85.33 ms) so SDL's 3-buffer ring (12288 frames /
    // 256 ms) never underflows mid-burst.
    SDL_SetHint(SDL_HINT_AUDIO_DEVICE_SAMPLE_FRAMES, "4096");
  }

  // Set app name for audio device identification
  SDL_SetAppMetadataProperty(SDL_PROP_APP_METADATA_NAME_STRING, "rexglue");

  SDLSubsystemResult subsystem_result;
  if (SDL_IsMainThread()) {
    InitializeAudioSubsystem(&subsystem_result);
  } else if (!SDL_RunOnMainThread(InitializeAudioSubsystem, &subsystem_result, true)) {
    REXAPU_ERROR(
        "SDL_RunOnMainThread() for audio initialization failed: {}; using paced silent "
        "fallback",
        SDL_GetError());
    silent_fallback_ = true;
    return true;
  }
  if (!subsystem_result.success) {
    REXAPU_ERROR("SDL_InitSubSystem(SDL_INIT_AUDIO) failed: {}; using paced silent fallback",
                 subsystem_result.error);
    silent_fallback_ = true;
    return true;
  }
  sdl_initialized_ = true;

  SDL_AudioSpec desired_spec = {};
  SDL_AudioSpec obtained_spec = {};
  SDL_AudioSpec preferred_spec = {};
  desired_spec.freq = frame_frequency_;
  desired_spec.format = SDL_AUDIO_F32LE;
  if (SDL_GetAudioDeviceFormat(SDL_AUDIO_DEVICE_DEFAULT_PLAYBACK, &preferred_spec, nullptr)) {
    REXAPU_INFO("Default playback device '{}' prefers {} Hz, {} channels, format {}",
                SDL_GetAudioDeviceName(SDL_AUDIO_DEVICE_DEFAULT_PLAYBACK), preferred_spec.freq,
                preferred_spec.channels, uint32_t(preferred_spec.format));
  } else {
    REXAPU_WARN("SDL_GetAudioDeviceFormat() before open failed: {}", SDL_GetError());
  }

  // The callback can provide either the guest's six channels or its existing
  // stereo downmix. Select stereo before opening stereo-only devices so
  // CoreAudio never has to start an unsupported six-channel queue merely to
  // discover the physical layout.
  const bool prefer_stereo = preferred_spec.channels > 0 && preferred_spec.channels < 6;
  desired_spec.channels = prefer_stereo ? 2 : frame_channels_;
  sdl_device_channels_ = desired_spec.channels;
  sdl_stream_ = SDL_OpenAudioDeviceStream(SDL_AUDIO_DEVICE_DEFAULT_PLAYBACK, &desired_spec,
                                          SDLCallback, this);
  if (!sdl_stream_) {
    if (desired_spec.channels != 2) {
      REXAPU_WARN("SDL_OpenAudioDeviceStream() for {} channels failed: {}; retrying stereo",
                  desired_spec.channels, SDL_GetError());
      desired_spec.channels = 2;
      sdl_device_channels_ = 2;
      sdl_stream_ = SDL_OpenAudioDeviceStream(SDL_AUDIO_DEVICE_DEFAULT_PLAYBACK, &desired_spec,
                                              SDLCallback, this);
    }
    if (!sdl_stream_) {
      REXAPU_ERROR(
          "SDL_OpenAudioDeviceStream() stereo fallback failed: {}; using paced silent "
          "fallback",
          SDL_GetError());
      silent_fallback_ = true;
      return true;
    }
  }

  SDL_AudioDeviceID sdl_device = SDL_GetAudioStreamDevice(sdl_stream_);
  if (!sdl_device) {
    REXAPU_ERROR("SDL_GetAudioStreamDevice() failed: {}; using paced silent fallback",
                 SDL_GetError());
    SDL_DestroyAudioStream(sdl_stream_);
    sdl_stream_ = nullptr;
    silent_fallback_ = true;
    return true;
  }

  int obtained_sample_frames = 0;
  if (!SDL_GetAudioDeviceFormat(sdl_device, &obtained_spec, &obtained_sample_frames)) {
    REXAPU_WARN("SDL_GetAudioDeviceFormat() failed: {}", SDL_GetError());
    obtained_spec = desired_spec;
  }

  REXAPU_INFO(
      "Opened playback stream with {} input channels; device is {} Hz, {} channels, "
      "format {}, sample_frames {}",
      desired_spec.channels, obtained_spec.freq, obtained_spec.channels,
      uint32_t(obtained_spec.format), obtained_sample_frames);

  callback_scratch_.resize(static_cast<size_t>(kMaxBatchBlocks) * channel_samples_ *
                           std::max<uint8_t>(sdl_device_channels_, 1));
  last_samples_.fill(0.0f);
  underrun_active_ = false;
  rebuffer_policy_.Reset();
  has_first_submit_ = false;
  // Wait for a small guest prebuffer before starting playback so large OS audio
  // bursts (e.g. Android Legacy AudioTrack 80 ms callbacks) do not drain an empty
  // queue into silence on startup.
  stream_started_ = (prebuffer_blocks_ == 0);
  if (stream_started_ && !SDL_ResumeAudioStreamDevice(sdl_stream_)) {
    REXAPU_ERROR("SDL_ResumeAudioStreamDevice() failed: {}; using paced silent fallback",
                 SDL_GetError());
    SDL_DestroyAudioStream(sdl_stream_);
    sdl_stream_ = nullptr;
    silent_fallback_ = true;
    return true;
  }

  return true;
}

void SDLAudioDriver::SubmitFrame(uint32_t frame_ptr) {
  if (silent_fallback_) {
    rex::thread::Sleep(std::chrono::microseconds(silent_frame_duration_microseconds_));
    const bool released = semaphore_->Release(1, nullptr);
    assert_true(released);
    return;
  }

  const auto input_frame = memory_->TranslateVirtual<float*>(frame_ptr);
  float* output_frame;
  {
    std::unique_lock<std::mutex> guard(frames_mutex_);
    if (frames_unused_.empty()) {
      output_frame = new float[frame_samples_];
    } else {
      output_frame = frames_unused_.top();
      frames_unused_.pop();
    }
  }

  std::memcpy(output_frame, input_frame, frame_samples_ * sizeof(float));
  bool guest_is_zero = true;
  for (uint32_t i = 0; i < frame_samples_; ++i) {
    if (output_frame[i] != 0.0f) {
      guest_is_zero = false;
      break;
    }
  }

  static uint32_t sdl_submit_count = 0;
  if (sdl_submit_count < 10) {
    REXAPU_DEBUG("SDLAudioDriver::SubmitFrame: frame_ptr={:08X} queued_count={}", frame_ptr,
                 frames_queued_.size() + 1);
    sdl_submit_count++;
  }

  bool start_now = false;
  {
    std::unique_lock<std::mutex> guard(frames_mutex_);
    if (guest_is_zero && stream_started_) {
      ++guest_zero_frames_;
    }
    frames_queued_.push(output_frame);
    PROFILE_BUFFER_QUEUE_DEPTH(static_cast<int64_t>(frames_queued_.size()));
    if (!stream_started_ && sdl_stream_) {
      const auto now = std::chrono::steady_clock::now();
      if (!has_first_submit_) {
        has_first_submit_ = true;
        first_submit_time_ = now;
      }
      if (frames_queued_.size() >= prebuffer_blocks_ ||
          (now - first_submit_time_) >= std::chrono::milliseconds(150)) {
        stream_started_ = true;
        start_now = true;
      }
    }
  }
  if (start_now && !SDL_ResumeAudioStreamDevice(sdl_stream_)) {
    REXAPU_WARN("SDL_ResumeAudioStreamDevice() after prebuffer failed: {}", SDL_GetError());
  }
}

void SDLAudioDriver::Pause() {
  if (!sdl_stream_) {
    FlushQueuedFrames();
    return;
  }
  if (!SDL_PauseAudioStreamDevice(sdl_stream_)) {
    REXAPU_WARN("SDL_PauseAudioStreamDevice() failed: {}", SDL_GetError());
  }
  Flush();
  std::unique_lock<std::mutex> guard(frames_mutex_);
  has_first_submit_ = false;
  stream_started_ = (prebuffer_blocks_ == 0);
}

void SDLAudioDriver::Resume() {
  if (sdl_stream_) {
    bool should_resume = false;
    {
      std::unique_lock<std::mutex> guard(frames_mutex_);
      if (!stream_started_ && frames_queued_.size() >= prebuffer_blocks_) {
        stream_started_ = true;
      }
      should_resume = stream_started_;
    }
    if (should_resume && !SDL_ResumeAudioStreamDevice(sdl_stream_)) {
      REXAPU_WARN("SDL_ResumeAudioStreamDevice() failed: {}", SDL_GetError());
    }
  }
}

void SDLAudioDriver::Flush() {
  if (!sdl_stream_) {
    FlushQueuedFrames();
    return;
  }
  if (!SDL_LockAudioStream(sdl_stream_)) {
    REXAPU_WARN("SDL_LockAudioStream() failed while flushing: {}", SDL_GetError());
    return;
  }
  FlushQueuedFrames();
  if (!SDL_ClearAudioStream(sdl_stream_)) {
    REXAPU_WARN("SDL_ClearAudioStream() failed: {}", SDL_GetError());
  }
  SDL_UnlockAudioStream(sdl_stream_);
}

void SDLAudioDriver::FlushQueuedFrames() {
  std::unique_lock<std::mutex> guard(frames_mutex_);
  while (!frames_queued_.empty()) {
    frames_unused_.push(frames_queued_.front());
    frames_queued_.pop();
  }
  last_samples_.fill(0.0f);
  underrun_active_ = false;
  rebuffer_policy_.Reset();
}

void SDLAudioDriver::Shutdown() {
  silent_fallback_ = false;
  if (sdl_stream_) {
    SDL_DestroyAudioStream(sdl_stream_);
    sdl_stream_ = nullptr;
  }
  if (sdl_initialized_) {
    if (SDL_IsMainThread()) {
      ShutdownAudioSubsystem(nullptr);
    } else if (!SDL_RunOnMainThread(ShutdownAudioSubsystem, nullptr, true)) {
      REXAPU_ERROR("SDL_RunOnMainThread() for audio shutdown failed: {}", SDL_GetError());
    }
    sdl_initialized_ = false;
  }
  std::unique_lock<std::mutex> guard(frames_mutex_);
  while (!frames_unused_.empty()) {
    delete[] frames_unused_.top();
    frames_unused_.pop();
  }
  while (!frames_queued_.empty()) {
    delete[] frames_queued_.front();
    frames_queued_.pop();
  }
}

void SDLAudioDriver::SDLCallback(void* userdata, SDL_AudioStream* stream, int additional_amount,
                                 [[maybe_unused]] int total_amount) {
  SCOPE_profile_cpu_f("apu");
  if (!userdata || !stream) {
    REXAPU_ERROR("SDLAudioDriver::SDLCallback called with nullptr.");
    return;
  }
  const auto driver = static_cast<SDLAudioDriver*>(userdata);
  const uint32_t channels = std::max<uint8_t>(driver->sdl_device_channels_, 1);
  const uint32_t block_samples = channel_samples_ * channels;
  const int block_bytes = static_cast<int>(sizeof(float) * block_samples);
  if (driver->callback_scratch_.size() < static_cast<size_t>(kMaxBatchBlocks) * block_samples) {
    REXAPU_ERROR("SDLAudioDriver::SDLCallback scratch buffer uninitialized");
    return;
  }

  // Gaps (no guest frame ready, silence played) counted and logged every
  // 10 s with the queue depth, so stutter reports can tell a starved guest
  // producer from an output-side problem.
  static uint32_t silent_fills = 0;
  static uint32_t filled = 0;
  static auto next_report = std::chrono::steady_clock::now() + std::chrono::seconds(10);

  const bool muted = REXCVAR_GET(audio_mute);
  const bool adaptive_rebuffer = REXCVAR_GET(audio_adaptive_rebuffer);
  while (additional_amount > 0) {
    const uint32_t needed_blocks =
        static_cast<uint32_t>((additional_amount + block_bytes - 1) / block_bytes);
    const uint32_t batch_target = std::min<uint32_t>(needed_blocks, kMaxBatchBlocks);

    std::array<float*, kMaxBatchBlocks> popped{};
    uint32_t popped_count = 0;
    size_t remaining_queued = 0;
    {
      std::unique_lock<std::mutex> guard(driver->frames_mutex_);
      if (const auto now = std::chrono::steady_clock::now(); now >= next_report) {
        const uint32_t guest_zero = driver->guest_zero_frames_;
        driver->guest_zero_frames_ = 0;
        if (silent_fills) {
          if (adaptive_rebuffer) {
            REXAPU_WARN(
                "audio: {} of {} blocks were silence (no guest frame ready), {} queued "
                "(rebuffer_target={} underruns={})",
                silent_fills, silent_fills + filled, driver->frames_queued_.size(),
                driver->rebuffer_policy_.target_blocks(),
                driver->rebuffer_policy_.underrun_events());
          } else {
            REXAPU_WARN("audio: {} of {} blocks were silence (no guest frame ready), {} queued",
                        silent_fills, silent_fills + filled, driver->frames_queued_.size());
          }
        } else if (filled) {
          REXAPU_INFO("audio: 10s stats filled={} silent=0 guest_zero={} queued={}",
                      filled, guest_zero, driver->frames_queued_.size());
        }
        silent_fills = filled = 0;
        next_report = now + std::chrono::seconds(10);
      }
      const uint32_t queued_before = static_cast<uint32_t>(driver->frames_queued_.size());
      bool hold_for_rebuffer = false;
      if (adaptive_rebuffer && queued_before > 0) {
        hold_for_rebuffer = driver->rebuffer_policy_.ShouldHoldForRebuffer(queued_before);
      }
      if (!hold_for_rebuffer) {
        while (popped_count < batch_target && !driver->frames_queued_.empty()) {
          popped[popped_count++] = driver->frames_queued_.front();
          driver->frames_queued_.pop();
        }
      }
      if (adaptive_rebuffer) {
        if (popped_count == 0 && !hold_for_rebuffer) {
          driver->rebuffer_policy_.OnUnderrun();
        } else if (popped_count > 0) {
          driver->rebuffer_policy_.OnPlaybackBlocks(popped_count);
        }
      } else if (driver->rebuffer_policy_.rebuffering()) {
        driver->rebuffer_policy_.Reset();
      }
      remaining_queued = driver->frames_queued_.size();
    }

    if (popped_count == 0) {
      static uint32_t sdl_callback_count = 0;
      const uint32_t silence_blocks = std::min<uint32_t>(needed_blocks, kMaxBatchBlocks);
      silent_fills += silence_blocks;
      if (sdl_callback_count < 10) {
        REXAPU_DEBUG("SDLCallback: no frames queued (silence)");
        sdl_callback_count++;
      }
      const size_t total_samples = static_cast<size_t>(silence_blocks) * block_samples;
      float* out = driver->callback_scratch_.data();
      std::memset(out, 0, total_samples * sizeof(float));
      if (!driver->underrun_active_) {
        // Short fade-out over the first block prevents sharp step-edge clicks.
        for (uint32_t s = 0; s < channel_samples_; ++s) {
          const float gain = 1.0f - (static_cast<float>(s) / static_cast<float>(channel_samples_));
          for (uint32_t c = 0; c < channels; ++c) {
            out[static_cast<size_t>(s) * channels + c] = driver->last_samples_[c] * gain;
          }
        }
        driver->last_samples_.fill(0.0f);
        driver->underrun_active_ = true;
      }
      const int out_bytes = static_cast<int>(silence_blocks) * block_bytes;
      if (!SDL_PutAudioStreamData(stream, out, out_bytes)) {
        REXAPU_ERROR("SDL_PutAudioStreamData() failed while filling silence: {}", SDL_GetError());
        break;
      }
      additional_amount -= out_bytes;
      (void)remaining_queued;
      continue;
    }

    filled += popped_count;
    float* out = driver->callback_scratch_.data();
    const int out_bytes = static_cast<int>(popped_count) * block_bytes;
    if (muted) {
      std::memset(out, 0, static_cast<size_t>(popped_count) * block_samples * sizeof(float));
      driver->last_samples_.fill(0.0f);
    } else {
      for (uint32_t i = 0; i < popped_count; ++i) {
        float* block_out = out + static_cast<size_t>(i) * block_samples;
        switch (driver->sdl_device_channels_) {
          case 2:
            conversion::sequential_6_BE_to_interleaved_2_LE(block_out, popped[i], channel_samples_);
            break;
          case 6:
            conversion::sequential_6_BE_to_interleaved_6_LE(block_out, popped[i], channel_samples_);
            break;
          default:
            assert_unhandled_case(driver->sdl_device_channels_);
            break;
        }
      }
      if (driver->underrun_active_) {
        constexpr uint32_t kFadeInSamples = 64;
        const uint32_t fade_len = std::min<uint32_t>(kFadeInSamples, channel_samples_);
        for (uint32_t s = 0; s < fade_len; ++s) {
          const float gain = static_cast<float>(s) / static_cast<float>(fade_len);
          for (uint32_t c = 0; c < channels; ++c) {
            out[static_cast<size_t>(s) * channels + c] *= gain;
          }
        }
        driver->underrun_active_ = false;
      }
      const size_t tail_base =
          static_cast<size_t>(popped_count * channel_samples_ - 1) * channels;
      for (uint32_t c = 0; c < channels; ++c) {
        driver->last_samples_[c] = out[tail_base + c];
      }
    }

    const bool put_ok = SDL_PutAudioStreamData(stream, out, out_bytes);
    {
      std::unique_lock<std::mutex> guard(driver->frames_mutex_);
      for (uint32_t i = 0; i < popped_count; ++i) {
        driver->frames_unused_.push(popped[i]);
      }
    }
    const bool rel_ok = driver->semaphore_->Release(static_cast<int>(popped_count), nullptr);
    assert_true(rel_ok);

    if (!put_ok) {
      REXAPU_ERROR("SDL_PutAudioStreamData() failed: {}", SDL_GetError());
      break;
    }
    additional_amount -= out_bytes;
  }
}

}  // namespace rex::audio::sdl
