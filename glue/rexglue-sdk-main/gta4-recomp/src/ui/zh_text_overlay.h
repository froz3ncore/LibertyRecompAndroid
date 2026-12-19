#pragma once

#include <memory>
#include <vector>

#include <rex/graphics/gta4_native/zh_overlay.h>
#include <rex/ui/imgui_dialog.h>
#include <rex/ui/immediate_drawer.h>
#include <rex/ui/window.h>

struct ImFont;

namespace gta4::ui {

// Renders full-resolution Chinese glyphs and high-DPI Latin text onto the
// host swapchain layer above GuestOutput and below virtual touch controls.
class ZhTextOverlayDialog final : public rex::ui::ImGuiDialog {
 public:
  ZhTextOverlayDialog(rex::ui::ImGuiDrawer* drawer,
                      rex::ui::ImmediateDrawer* immediate,
                      rex::ui::Window* window,
                      ImFont* latin_font);
  ~ZhTextOverlayDialog() override;

 protected:
  void OnDraw(ImGuiIO& io) override;

 private:
  bool EnsureTextures();

  rex::ui::ImGuiDrawer* drawer_ = nullptr;
  rex::ui::ImmediateDrawer* immediate_ = nullptr;
  rex::ui::Window* window_ = nullptr;
  ImFont* latin_font_ = nullptr;
  const gta4::zh_overlay::Pack* pack_ = nullptr;
  bool textures_attempted_ = false;
  bool textures_ready_ = false;
  std::vector<std::unique_ptr<rex::ui::ImmediateTexture>> page_textures_;
  std::vector<gta4::zh_overlay::OverlayItem> frame_items_;
};

}  // namespace gta4::ui
