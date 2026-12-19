#include <android/log.h>
#include <jni.h>

#include <cstdint>
#include <mutex>

#include <rex/input/input_system.h>

namespace {

std::mutex g_vib_jni_mutex;
JavaVM* g_vm = nullptr;
jobject g_activity = nullptr;
jmethodID g_set_vibration_method = nullptr;

struct ScopedJniEnv {
  JNIEnv* env = nullptr;
  bool attached = false;

  explicit ScopedJniEnv(JavaVM* vm) {
    if (!vm) return;
    const jint status = vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
      if (vm->AttachCurrentThread(&env, nullptr) == JNI_OK) {
        attached = true;
      } else {
        env = nullptr;
      }
    } else if (status != JNI_OK) {
      env = nullptr;
    }
  }

  ~ScopedJniEnv() {
    if (attached && g_vm) {
      g_vm->DetachCurrentThread();
    }
  }
};

void DispatchAndroidPhoneVibration(uint16_t left_motor, uint16_t right_motor) {
  std::lock_guard lock(g_vib_jni_mutex);
  if (!g_vm || !g_activity || !g_set_vibration_method) {
    return;
  }
  ScopedJniEnv jni(g_vm);
  if (!jni.env) {
    return;
  }
  jni.env->CallVoidMethod(g_activity, g_set_vibration_method, static_cast<jint>(left_motor),
                          static_cast<jint>(right_motor));
  if (jni.env->ExceptionCheck()) {
    jni.env->ExceptionClear();
  }
}

}  // namespace

extern "C" JNIEXPORT __attribute__((used)) void JNICALL
Java_com_libertyrecomp_LibertyActivity_nativeInitPhoneVibration(JNIEnv* env, jobject thiz) {
  std::lock_guard lock(g_vib_jni_mutex);
  if (!g_vm && env->GetJavaVM(&g_vm) != JNI_OK) {
    __android_log_print(ANDROID_LOG_WARN, "LibertyRecomp", "phone-vib: GetJavaVM failed");
    return;
  }
  if (g_activity) {
    env->DeleteGlobalRef(g_activity);
    g_activity = nullptr;
  }
  g_set_vibration_method = nullptr;
  if (!thiz) {
    rex::input::SetPhoneVibrationCallback(nullptr);
    return;
  }
  jclass cls = env->GetObjectClass(thiz);
  if (!cls) {
    rex::input::SetPhoneVibrationCallback(nullptr);
    return;
  }
  g_set_vibration_method = env->GetMethodID(cls, "setPhoneVibration", "(II)V");
  env->DeleteLocalRef(cls);
  if (env->ExceptionCheck()) {
    env->ExceptionClear();
    g_set_vibration_method = nullptr;
  }
  if (!g_set_vibration_method) {
    __android_log_print(ANDROID_LOG_WARN, "LibertyRecomp", "phone-vib: setPhoneVibration missing");
    rex::input::SetPhoneVibrationCallback(nullptr);
    return;
  }
  g_activity = env->NewGlobalRef(thiz);
  rex::input::SetPhoneVibrationCallback(&DispatchAndroidPhoneVibration);
}

extern "C" JNIEXPORT __attribute__((used)) void JNICALL
Java_com_libertyrecomp_LibertyActivity_nativeClearPhoneVibration(JNIEnv* env, jobject /*thiz*/) {
  rex::input::SetPhoneVibrationCallback(nullptr);
  std::lock_guard lock(g_vib_jni_mutex);
  if (g_activity && env) {
    env->DeleteGlobalRef(g_activity);
  }
  g_activity = nullptr;
  g_set_vibration_method = nullptr;
}
