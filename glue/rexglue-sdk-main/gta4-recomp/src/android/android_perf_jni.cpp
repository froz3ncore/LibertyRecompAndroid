// JNI feed for the Java-side debug OSD (LibertyActivity).
//
// The overlay polls this once a second and prints FPS, frame time, draw calls
// and the audio queue. Values come from the engine's perf counter registry,
// which only records while the runtime was started with
//     --diagnostics=true --diagnostics_categories=native-profiler
// Without those flags every read returns 0 and the overlay shows "FPS n/a",
// so Java does not have to know whether instrumentation is on.
//
// CPU load, memory and battery draw are read on the Java side instead:
// /sys/class/power_supply and /sys/class/kgsl are denied to app processes by
// SELinux, so sysfs is not an option and BatteryManager is the only source for
// the current draw. GPU utilisation has no unprivileged source at all.
//
// `used` keeps the symbol through ThinLTO: no native translation unit calls it
// (Java does), so the linker would otherwise internalise and drop it and the
// JNI lookup would fail at run time.

#include <jni.h>

#include <rex/perf/counter.h>

namespace {

// The snapshot, not the live counter: Profiler::Flip() moves the per-frame
// values (fps, frame time) into the snapshot and zeroes the live ones, so a
// reader between two flips would mostly see zeroes.
jfloat ReadCounter(rex::perf::CounterId id) {
  return static_cast<jfloat>(rex::perf::GetSnapshotCounter(id));
}

}  // namespace

// Layout: [0] fps, [1] frame time ms, [2] draw calls, [3] audio queue depth,
//         [4] audio latency ms, [5] XMA frames decoded.
extern "C" JNIEXPORT __attribute__((used)) jfloatArray JNICALL
Java_com_libertyrecomp_LibertyActivity_nativeGetPerf(JNIEnv* env, jclass /*clazz*/) {
  jfloat values[6];
  values[0] = ReadCounter(rex::perf::CounterId::kFps);
  values[1] = ReadCounter(rex::perf::CounterId::kFrameTimeUs) / 1000.0f;
  values[2] = ReadCounter(rex::perf::CounterId::kDrawCalls);
  values[3] = ReadCounter(rex::perf::CounterId::kBufferQueueDepth);
  values[4] = ReadCounter(rex::perf::CounterId::kAudioFrameLatencyUs) / 1000.0f;
  values[5] = ReadCounter(rex::perf::CounterId::kXmaFramesDecoded);

  jfloatArray out = env->NewFloatArray(6);
  if (out)
    env->SetFloatArrayRegion(out, 0, 6, values);
  return out;
}
