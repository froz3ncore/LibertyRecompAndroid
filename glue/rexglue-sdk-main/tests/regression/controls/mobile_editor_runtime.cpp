#include "input/context_touch_settings.h"
#include <cassert>
#include <cmath>
#include <iostream>
using namespace gta4::input;
using M = ContextTouchMode;
using A = TouchAction;

int main() {
  ContextTouchViewport v{};
  v.focused = v.valid = v.host_space = true;
  for (float h : {360.f, 720.f, 1080.f}) {
    v.safe_height = v.output_height = h;
    v.safe_width = v.output_width = h * 16 / 9;
    for (auto mode : {M::kOnFoot, M::kVehicleAutomobile, M::kVehicleHelicopter, M::kVehicleBoat,
                      M::kVehiclePassenger, M::kVehicleBike}) {
      auto layout = BuildContextTouchLayout(mode, v, {}, {.contextual=true, .editing=true});
      for (auto a : {A::kEditProfile, A::kEditDone, A::kEditUndo, A::kEditRedo}) {
        bool visible = false;
        for (const auto& c : layout.controls)
          if (c.action == a && c.visible) visible = true;
        assert(visible);
      }
    }
  }
  const auto fresh = [&] { return BuildContextTouchLayout(M::kOnFoot, v, {}, {.contextual=true}); };
  auto layout = fresh();
  const auto moved = [&] {
    auto check = fresh();
    ApplyContextTouchSavedLayout(check);
    for (const auto& c : check.controls)
      if (c.action == A::kJumpClimb && std::abs(c.center_x-900.f)<.01f) return true;
    return false;
  };
  BeginContextTouchEdit();
  assert(SetContextTouchPlacement(layout, A::kJumpClimb, 900, 500, 55));
  assert(moved());
  HandleContextTouchEditorAction(A::kEditUndo, layout);
  assert(!moved());
  HandleContextTouchEditorAction(A::kEditRedo, layout);
  assert(moved());
  HandleContextTouchEditorAction(A::kEditReset, layout);
  assert(!moved());
  HandleContextTouchEditorAction(A::kEditUndo, layout);
  assert(moved());
  HandleContextTouchEditorAction(A::kEditLarger, layout);
  HandleContextTouchEditorAction(A::kEditRedo, layout);
  assert(moved() && GetContextTouchPreferences().button_scale > 1.f);

  // Per-button opacity cycle, preservation across drag, and undo.
  const auto button_opacity = [&] {
    auto check = fresh();
    ApplyContextTouchSavedLayout(check);
    for (const auto& c : check.controls)
      if (c.action == A::kJumpClimb) return c.opacity_scale;
    return -1.f;
  };
  assert(std::abs(button_opacity() - 1.0f) < 0.01f);
  HandleContextTouchEditorAction(A::kEditOpacity, layout, A::kJumpClimb);
  assert(std::abs(button_opacity() - 0.75f) < 0.01f);
  HandleContextTouchEditorAction(A::kEditOpacity, layout, A::kJumpClimb);
  assert(std::abs(button_opacity() - 0.50f) < 0.01f);
  // Moving preserves custom button opacity.
  assert(SetContextTouchPlacement(layout, A::kJumpClimb, 910, 510, 55));
  assert(std::abs(button_opacity() - 0.50f) < 0.01f);
  HandleContextTouchEditorAction(A::kEditUndo, layout);
  assert(std::abs(button_opacity() - 0.75f) < 0.01f);

  // 3-way stick mode cycle: Floating (1) -> Invisible (2) -> Fixed (0) -> Floating (1).
  assert(GetContextTouchPreferences().StickMode() == 1);
  HandleContextTouchEditorAction(A::kEditFloating, layout);
  assert(GetContextTouchPreferences().StickMode() == 2);
  HandleContextTouchEditorAction(A::kEditFloating, layout);
  assert(GetContextTouchPreferences().StickMode() == 0);
  HandleContextTouchEditorAction(A::kEditFloating, layout);
  assert(GetContextTouchPreferences().StickMode() == 1);

  // Persistence round-trip of invisible_stick, aim_lock, and per-button opacity_scale.
  {
    const auto ini = std::filesystem::path("out/build/qa-touch/tmp/touch_parity_test.ini");
    std::error_code ec;
    std::filesystem::remove(ini, ec);
    ConfigureContextTouchSettings(ini);
    auto p = GetContextTouchPreferences();
    p.SetStickMode(2);
    p.aim_lock = true;
    SetContextTouchPreferences(p);
    assert(SetContextTouchPlacement(layout, A::kJumpClimb, 900, 500, 55));
    assert(CycleContextTouchButtonOpacity(layout, A::kJumpClimb));
    assert(FlushContextTouchSettings());

    // Reload into fresh path cache by switching path and back.
    ConfigureContextTouchSettings(std::filesystem::path("out/build/qa-touch/tmp/other.ini"));
    ConfigureContextTouchSettings(ini);
    const auto loaded = GetContextTouchPreferences();
    assert(loaded.StickMode() == 2 && loaded.invisible_stick && loaded.aim_lock);
    assert(std::abs(button_opacity() - 0.75f) < 0.01f);
    std::filesystem::remove(ini, ec);
  }
  std::cout << "PASS editor controls, placements, per-button opacity, 3-way stick, aim_lock, undo/redo and persistence\n";
}
