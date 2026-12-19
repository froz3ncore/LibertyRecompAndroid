#include <cassert>
#include <cstdio>

#include "input/sdl/gamepad_filter.h"

int main() {
  using rex::input::sdl::IsIgnoredAndroidGamepadName;

  // Phantom / virtual OEM Android devices that must NOT hide touch controls
  assert(IsIgnoredAndroidGamepadName("uinput-xiaomi"));
  assert(IsIgnoredAndroidGamepadName("UINPUT-FPC"));
  assert(IsIgnoredAndroidGamepadName("goodix_fingerprint"));
  assert(IsIgnoredAndroidGamepadName("gpio-keys"));
  assert(IsIgnoredAndroidGamepadName("pmic_pwrkey"));
  assert(IsIgnoredAndroidGamepadName("tuna-mtp-snd-card Headset Jack"));
  assert(IsIgnoredAndroidGamepadName("Xiaomi Smart Band 9 9C76"));
  assert(IsIgnoredAndroidGamepadName("NVTCapacitiveTouchScreen"));
  assert(IsIgnoredAndroidGamepadName("Virtual Gamepad"));

  // Real physical game controllers that MUST hide touch controls in auto mode
  assert(!IsIgnoredAndroidGamepadName("Xbox Wireless Controller"));
  assert(!IsIgnoredAndroidGamepadName("DualSense Wireless Controller"));
  assert(!IsIgnoredAndroidGamepadName("Sony Interactive Entertainment Wireless Controller"));
  assert(!IsIgnoredAndroidGamepadName("GameSir-G8 Galileo"));
  assert(!IsIgnoredAndroidGamepadName("Flydigi Vader 4 Pro"));
  assert(!IsIgnoredAndroidGamepadName("8BitDo Pro 2"));
  assert(!IsIgnoredAndroidGamepadName("Backbone One"));
  assert(!IsIgnoredAndroidGamepadName("Nintendo Switch Pro Controller"));
  assert(!IsIgnoredAndroidGamepadName("Retroid Pocket Controller"));
  assert(!IsIgnoredAndroidGamepadName(""));

  std::puts("gamepad_filter_runtime: PASS");
  return 0;
}
