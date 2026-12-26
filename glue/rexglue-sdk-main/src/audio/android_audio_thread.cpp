#include "android_audio_thread.h"

#include <android/log.h>
#include <sched.h>
#include <sys/resource.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>
#include <limits>
#include <string>

#include <rex/cvar.h>

REXCVAR_DEFINE_BOOL(audio_use_little_cores, false, "Audio",
                    "Android: run guest audio mixing and XMA decoding on available little cores")
    .lifecycle(rex::cvar::Lifecycle::kRequiresRestart);

namespace rex::audio {
namespace {

unsigned ReadCpuMetric(int cpu, const char* metric) {
  char path[128];
  std::snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/%s", cpu, metric);
  auto* file = std::fopen(path, "r");
  if (!file) return 0;
  unsigned value = 0;
  const bool read = std::fscanf(file, "%u", &value) == 1;
  std::fclose(file);
  return read ? value : 0;
}

bool FindSmallestTier(const cpu_set_t& allowed, const char* metric, cpu_set_t& selected) {
  CPU_ZERO(&selected);
  unsigned minimum = std::numeric_limits<unsigned>::max();
  for (int cpu = 0; cpu < CPU_SETSIZE; ++cpu) {
    if (!CPU_ISSET(cpu, &allowed)) continue;
    const auto value = ReadCpuMetric(cpu, metric);
    // Only compare a metric when every eligible CPU reports it.
    if (!value) return false;
    if (value < minimum) {
      minimum = value;
      CPU_ZERO(&selected);
    }
    if (value == minimum) CPU_SET(cpu, &selected);
  }
  return true;
}

void ApplyLittleCoreAffinity(const char* name) {
  cpu_set_t allowed;
  if (sched_getaffinity(0, sizeof(allowed), &allowed) != 0) {
    __android_log_print(ANDROID_LOG_WARN, "LibertyRecomp",
                        "audio-affinity %s sched_getaffinity failed errno=%d", name, errno);
    return;
  }

  cpu_set_t selected;
  const char* metric = "cpu_capacity";
  if (!FindSmallestTier(allowed, metric, selected)) {
    metric = "cpufreq/cpuinfo_max_freq";
    if (!FindSmallestTier(allowed, metric, selected)) {
      __android_log_print(ANDROID_LOG_WARN, "LibertyRecomp",
                          "audio-affinity %s CPU topology unavailable; using system scheduling", name);
      return;
    }
  }
  if (CPU_COUNT(&selected) == 0 || CPU_EQUAL(&allowed, &selected)) {
    __android_log_print(ANDROID_LOG_INFO, "LibertyRecomp",
                        "audio-affinity %s one eligible CPU tier; using system scheduling", name);
    return;
  }
  if (sched_setaffinity(0, sizeof(selected), &selected) != 0) {
    __android_log_print(ANDROID_LOG_WARN, "LibertyRecomp",
                        "audio-affinity %s sched_setaffinity failed errno=%d", name, errno);
    return;
  }
  cpu_set_t effective;
  const bool read_effective = sched_getaffinity(0, sizeof(effective), &effective) == 0;
  const auto& mask = read_effective ? effective : selected;
  std::string cpus;
  for (int cpu = 0; cpu < CPU_SETSIZE; ++cpu) {
    if (!CPU_ISSET(cpu, &mask)) continue;
    if (!cpus.empty()) cpus += ',';
    cpus += std::to_string(cpu);
  }
  __android_log_print(ANDROID_LOG_INFO, "LibertyRecomp",
                      "audio-affinity %s tid=%d %s_cpus=%s metric=%s", name, int(gettid()),
                      read_effective ? "effective" : "requested", cpus.c_str(), metric);
}

}  // namespace

void ConfigureAndroidAudioThread(const char* name) {
  const int result = setpriority(PRIO_PROCESS, gettid(), -16);
  __android_log_print(ANDROID_LOG_WARN, "LibertyRecomp",
                      "audio-priority %s tid=%d result=%d errno=%d", name, int(gettid()),
                      result, result ? errno : 0);
  if (REXCVAR_GET(audio_use_little_cores)) ApplyLittleCoreAffinity(name);
}

}  // namespace rex::audio
