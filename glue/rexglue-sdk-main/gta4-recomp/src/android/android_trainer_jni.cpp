#include <jni.h>

#include "gta4_touch_coordinator.h"
#include "gta4_trainer.h"

// The Android UI thread can submit commands, inspect telemetry, and notify
// menu visibility. Only the game thread executes script natives.
extern "C" JNIEXPORT __attribute__((used)) jint JNICALL
Java_com_libertyrecomp_LibertyActivity_nativeTrainerSubmit(JNIEnv*, jclass, jint action,
                                                           jint arg0, jint arg1) {
  return gta4::trainer::Submit(action, arg0, arg1);
}

extern "C" JNIEXPORT __attribute__((used)) jint JNICALL
Java_com_libertyrecomp_LibertyActivity_nativeTrainerStatus(JNIEnv*, jclass) {
  return gta4::trainer::Status();
}

extern "C" JNIEXPORT __attribute__((used)) jintArray JNICALL
Java_com_libertyrecomp_LibertyActivity_nativeTrainerState(JNIEnv* env, jclass) {
  const auto state = gta4::trainer::State();
  jintArray out = env->NewIntArray(static_cast<jsize>(state.size()));
  if (!out)
    return nullptr;
  env->SetIntArrayRegion(out, 0, static_cast<jsize>(state.size()), state.data());
  return out;
}

extern "C" JNIEXPORT __attribute__((used)) void JNICALL
Java_com_libertyrecomp_LibertyActivity_nativeTrainerSetMenuOpen(JNIEnv*, jclass, jboolean open) {
  const bool is_open = (open == JNI_TRUE);
  GTA4_SetTouchTrainerMenuOpen(is_open);
  gta4::trainer::SetMenuOpen(is_open);
}
