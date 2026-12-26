#include "postfx_compiler.h"

#include <jni.h>
#include <nlohmann/json.hpp>

namespace {
std::string Read(JNIEnv* env, jbyteArray data) {
  if (!data) return {};
  const auto size = env->GetArrayLength(data);
  if (size < 0 || size > rex::ui::vulkan::postfx::kMaxSourceBytes) return {};
  std::string result(size, '\0');
  env->GetByteArrayRegion(data, 0, size, reinterpret_cast<jbyte*>(result.data()));
  return result;
}
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_libertyrecomp_PostFxSettings_nativeInspect(
    JNIEnv* env, jclass, jbyteArray source, jbyteArray header) {
  using namespace rex::ui::vulkan::postfx;
  nlohmann::json metadata;
  try {
    Effect effect;
    std::string error;
    if (!Compile(Read(env, source), Read(env, header), 1280, 720, effect, error)) {
      metadata["error"] = error.substr(0, 2000);
    } else {
      metadata["parameters"] = nlohmann::json::array();
      for (const auto& parameter : effect.parameters) {
        if (parameter.label.empty()) continue;
        metadata["parameters"].push_back({
            {"id", parameter.name}, {"label", parameter.label},
            {"type", int(parameter.type)}, {"initial", parameter.initial},
            {"min", parameter.minimum}, {"max", parameter.maximum}, {"step", parameter.step},
        });
      }
    }
  } catch (const std::exception& error) {
    metadata = {{"error", error.what()}};
  }
  const std::string json = metadata.dump(-1, ' ', false, nlohmann::json::error_handler_t::replace);
  jbyteArray result = env->NewByteArray(jsize(json.size()));
  if (result) {
    env->SetByteArrayRegion(result, 0, jsize(json.size()),
                            reinterpret_cast<const jbyte*>(json.data()));
  }
  return result;
}
