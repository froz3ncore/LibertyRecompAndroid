#include "input/context_touch_overlay.h"

#include <algorithm>
#include <cctype>
#include <fstream>
#include <mutex>
#include <vector>
#if defined(__ANDROID__)
#include <jni.h>
#endif
#include <rex/input/absolute_pointer.h>
#include <rex/ui/image_decode.h>

#include "input/context_touch_settings.h"
#include "input/gamepad_touch_overlay.h"
#include "input/liberty_touch_overlay.h"

namespace gta4::input {

#if defined(__ANDROID__)
namespace {
struct AndroidLabels {
  int width = 0, height = 0, columns = 0;
  std::vector<std::string> keys;
  std::vector<jint> pixels;
};
std::mutex labels_mutex;
std::shared_ptr<const AndroidLabels> android_labels;
}  // namespace

// SDLActivity loads the library before starting the game thread. Only the
// render thread creates and owns the texture, including after a surface reset.
extern "C" JNIEXPORT __attribute__((used)) void JNICALL
Java_com_libertyrecomp_TouchLabels_nativeInstall(JNIEnv* env, jclass, jobjectArray keys,
                                                jintArray pixels, jint width, jint height, jint columns) {
  if (!keys || !pixels || width <= 0 || height <= 0 || width > 2048 || height > 2048 ||
      columns <= 0 || columns > width || env->GetArrayLength(pixels) != width * height) return;
  const int count = env->GetArrayLength(keys);
  if (count <= 0 || count > 512) return;
  auto atlas = std::make_shared<AndroidLabels>();
  atlas->width = width;
  atlas->height = height;
  atlas->columns = columns;
  for (int i = 0; i < count; ++i) {
    auto name = static_cast<jstring>(env->GetObjectArrayElement(keys, i));
    if (!name) return;
    const char* key = env->GetStringUTFChars(name, nullptr);
    if (!key) return;
    atlas->keys.emplace_back(key);
    env->ReleaseStringUTFChars(name, key);
    env->DeleteLocalRef(name);
  }
  atlas->pixels.resize(width * height);
  env->GetIntArrayRegion(pixels, 0, width * height, atlas->pixels.data());
  if (env->ExceptionCheck()) return;
  // White RGB even on transparent texels avoids dark fringes during filtering.
  for (auto& p : atlas->pixels) p |= 0x00FFFFFF;
  std::lock_guard lock(labels_mutex);
  android_labels = std::move(atlas);
}
#endif

ContextTouchOverlay::ContextTouchOverlay(rex::ui::ImGuiDrawer* drawer,
                                         rex::ui::ImmediateDrawer* immediate,
                                         std::filesystem::path icon_directory,
                                         rex::ui::Window* window)
    : ImGuiDialog(drawer), immediate_(immediate), icon_directory_(std::move(icon_directory)) {
  if (window) editor_mouse_ = std::make_unique<ContextTouchEditorMouse>(window);
}

void ContextTouchOverlay::InitializeLabels() {
  labels_initialized_ = true;
#if defined(__ANDROID__)
  const auto atlas = [] {
    std::lock_guard lock(labels_mutex);
    return android_labels;
  }();
  if (atlas && immediate_) {
    label_texture_ = immediate_->CreateTexture(atlas->width, atlas->height,
        rex::ui::ImmediateTextureFilter::kLinear, false,
        reinterpret_cast<const uint8_t*>(atlas->pixels.data()));
    if (label_texture_) {
      const int cols = atlas->columns;
      const int rows = (static_cast<int>(atlas->keys.size()) + cols - 1) / cols;
      for (int i = 0; i < static_cast<int>(atlas->keys.size()); ++i) {
        const float u = float(i % cols) / cols, v = float(i / cols) / rows;
        labels_.emplace(atlas->keys[i], ContextTouchIcon{
            static_cast<ImTextureID>(reinterpret_cast<uintptr_t>(label_texture_.get())),
            {u, v}, {u + 1.0f / cols, v + 1.0f / rows}, 2.0f});
      }
    }
  }
#endif
}

void ContextTouchOverlay::SetIconResolver(ContextTouchIconResolver resolver, void* context) noexcept {
  icon_resolver_ = resolver;
  icon_context_ = context;
}

bool ContextTouchOverlay::ResolveIcon(void* context, std::string_view id, ContextTouchIcon* icon) {
  auto& self = *static_cast<ContextTouchOverlay*>(context);
  if (icon && id.starts_with('#')) {
    if (self.labels_.empty()) return false;
    auto label = self.labels_.find(std::string(id.substr(1)));
    if (label == self.labels_.end()) return false;
    *icon = label->second;
    return true;
  }
  if (!icon || !self.immediate_ || self.icon_directory_.empty() || id.empty() ||
      !std::all_of(id.begin(), id.end(), [](unsigned char c) { return std::isalnum(c) || c == '_'; })) return false;
  const std::string key(id);
  auto found = self.icons_.find(key);
  if (found == self.icons_.end()) {
    if (self.icons_.size() >= 256) return false;
    std::unique_ptr<rex::ui::ImmediateTexture> texture;
    std::ifstream file(self.icon_directory_ / (key + ".png"), std::ios::binary | std::ios::ate);
    if (file) {
      const auto length = file.tellg();
      if (length > 0 && length <= 4194304) {
        std::vector<uint8_t> bytes(static_cast<size_t>(length));
        file.seekg(0);
        if (file.read(reinterpret_cast<char*>(bytes.data()), length)) {
          int width = 0, height = 0;
          const auto rgba = rex::ui::DecodeImageRGBA(bytes.data(), bytes.size(), width, height, 1024, 1024);
          if (!rgba.empty() && width > 0 && height > 0 &&
              rgba.size() <= 33554432 - self.decoded_icon_bytes_) {
            texture = self.immediate_->CreateTexture(static_cast<uint32_t>(width),
                static_cast<uint32_t>(height), rex::ui::ImmediateTextureFilter::kLinear, false, rgba.data());
            if (texture) self.decoded_icon_bytes_ += rgba.size();
          }
        }
      }
    }
    found = self.icons_.emplace(key, std::move(texture)).first;
  }
  if (!found->second) return false;
  icon->texture = static_cast<ImTextureID>(reinterpret_cast<uintptr_t>(found->second.get()));
  icon->aspect = float(found->second->width) / float(found->second->height);
  return true;
}

void ContextTouchOverlay::OnDraw(ImGuiIO& io) {
  (void)FlushContextTouchSettings();
  SetLibertyIconResolver(icon_resolver_ ? icon_resolver_ : ResolveIcon,
                         icon_resolver_ ? icon_context_ : this);
  if (GamepadTouchLayoutSelected()) {
    repaint_needed_ = UpdateAndDrawGamepadTouchOverlay(
        ImGui::GetForegroundDrawList(), ImGui::GetFont(), ImGui::GetFontSize(), io.DisplaySize.x,
        io.DisplaySize.y);
    return;
  }
  const auto snapshot = GetContextTouchDrawableOverlaySnapshot();
  if (snapshot.visible && !labels_initialized_) InitializeLabels();
  repaint_needed_ = snapshot.visible && snapshot.layout.mode != ContextTouchMode::kFrontend &&
                    snapshot.layout.mode != ContextTouchMode::kMap;
  DrawContextTouchOverlay(ImGui::GetForegroundDrawList(), ImGui::GetFont(), ImGui::GetFontSize(),
                          snapshot, io.DisplaySize.x, io.DisplaySize.y,
                          icon_resolver_ ? icon_resolver_ : ResolveIcon,
                          icon_resolver_ ? icon_context_ : this);
}

}  // namespace gta4::input
