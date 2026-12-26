#pragma once

#include <vulkan/vulkan_core.h>

#if defined(__ANDROID__)
#include <chrono>
#include <cstdint>
#include <string>
#endif

namespace rex::ui::vulkan {

#if defined(__ANDROID__)
class GpuWatchdogCall {
 public:
  explicit GpuWatchdogCall(const char* operation);
  ~GpuWatchdogCall();
  GpuWatchdogCall(const GpuWatchdogCall&) = delete;
  GpuWatchdogCall& operator=(const GpuWatchdogCall&) = delete;

  void Complete(VkResult result);
  static std::string Failure(uint64_t foreground_ms);

 private:
  const char* operation_;
  std::chrono::steady_clock::time_point start_;
  GpuWatchdogCall* next_ = nullptr;
  GpuWatchdogCall* previous_ = nullptr;
};
#endif

template <typename Operation>
VkResult WatchGpuCall([[maybe_unused]] const char* name, Operation operation) {
#if defined(__ANDROID__)
  GpuWatchdogCall call(name);
  const VkResult result = operation();
  call.Complete(result);
  return result;
#else
  return operation();
#endif
}

}  // namespace rex::ui::vulkan
