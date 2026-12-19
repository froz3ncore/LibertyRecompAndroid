#pragma once

#include <cctype>
#include <string_view>

namespace rex::input::sdl {

inline bool ContainsAsciiCaseInsensitive(std::string_view haystack,
                                         std::string_view needle) noexcept {
  if (needle.empty() || haystack.size() < needle.size()) return false;
  for (size_t i = 0; i + needle.size() <= haystack.size(); ++i) {
    bool match = true;
    for (size_t j = 0; j < needle.size(); ++j) {
      const unsigned char a = static_cast<unsigned char>(haystack[i + j]);
      const unsigned char b = static_cast<unsigned char>(needle[j]);
      if (std::tolower(a) != std::tolower(b)) {
        match = false;
        break;
      }
    }
    if (match) return true;
  }
  return false;
}

// Android OEMs (e.g. HyperOS/MIUI "uinput-xiaomi", fingerprint sensors,
// gpio-keys, headsets, smart bands) register permanent system input devices
// with GAMEPAD/KEYBOARD flags that SDL3 exposes as gamepads even when no
// physical controller is connected. Ignoring them lets touch_controls=auto
// show touch buttons normally and auto-hide them when a real controller joins.
inline bool IsIgnoredAndroidGamepadName(std::string_view name) noexcept {
  if (name.empty()) return false;
  static constexpr std::string_view kIgnoredSubstrings[] = {
      "uinput",
      "fingerprint",
      "goodix",
      "fpc",
      "silead",
      "gpio-keys",
      "pmic",
      "qpnp",
      "headset",
      "earphone",
      "smart band",
      "mi band",
      "touchscreen",
      "xiaomi-touch",
      "virtual",
  };
  for (const auto token : kIgnoredSubstrings) {
    if (ContainsAsciiCaseInsensitive(name, token)) return true;
  }
  return false;
}

}  // namespace rex::input::sdl
