#pragma once

#include <cstdint>
#include <filesystem>

#include "input/context_touch_layout.h"

namespace gta4::input {

struct ContextTouchPreferences {
  float button_scale = 1.0f;
  float opacity = 0.65f;
  float camera_sensitivity = 1.0f;
  float aim_sensitivity = 0.35f;
  float vehicle_sensitivity = 1.0f;
  float flight_sensitivity = 1.0f;
  bool left_handed = false;
  bool floating_stick = true;
  bool invert_camera_y = false;
  bool haptics = true;
  bool invisible_stick = false;
  bool aim_lock = false;

  // 0 = fixed, 1 = floating, 2 = invisible (floating origin, hidden until touched).
  uint8_t StickMode() const noexcept {
    return !floating_stick ? 0 : (invisible_stick ? 2 : 1);
  }
  void SetStickMode(uint8_t mode) noexcept {
    floating_stick = mode != 0;
    invisible_stick = mode == 2;
  }
};

// Preferences and placements are copied across the input/render boundary.
void ConfigureContextTouchSettings(const std::filesystem::path& path) noexcept;
ContextTouchPreferences GetContextTouchPreferences() noexcept;
void SetContextTouchPreferences(ContextTouchPreferences preferences) noexcept;
bool FlushContextTouchSettings() noexcept;
bool ContextTouchEditorOpen() noexcept;
void SetContextTouchEditorOpen(bool open) noexcept;
void BeginContextTouchEdit() noexcept;
void ClearContextTouchHistory() noexcept;
void ApplyContextTouchSavedLayout(ContextTouchLayout& layout) noexcept;
bool SetContextTouchPlacement(const ContextTouchLayout& layout, TouchAction action,
                             float x, float y, float radius) noexcept;
bool CycleContextTouchButtonOpacity(const ContextTouchLayout& layout, TouchAction action) noexcept;
void RestoreContextTouchLayout(const ContextTouchLayout& layout) noexcept;
void HandleContextTouchEditorAction(TouchAction action, const ContextTouchLayout& layout,
                                    TouchAction selected = TouchAction::kNone) noexcept;

}  // namespace gta4::input
