#pragma once

#include <algorithm>
#include <array>
#include <cstdint>
#include <cstdlib>
#include <fstream>
#include <span>
#include <string_view>

namespace gta4::zh_menu {
// Only the five verified glyphs from the optional local language pack.
// Cells 250..254 are transparent in all three base-game vector atlases.
constexpr unsigned kFirstCell = 250, kCount = 5, kSide = 32;
using Tiles = std::array<uint8_t, kCount * kSide * kSide>;

inline const Tiles* Load() {
  static Tiles tiles{};
  static const bool ok = [] {
    const char* path = std::getenv("LIBERTY_ZH_MENU");
    if (!path || !*path) return false;
    std::ifstream in(path, std::ios::binary);
    if (!in.read(reinterpret_cast<char*>(tiles.data()), tiles.size()) ||
        in.peek() != std::char_traits<char>::eof()) return false;
    uint32_t hash = 2166136261u;
    for (uint8_t v : tiles) hash = (hash ^ v) * 16777619u;
    return hash == 0x2FA6A242u;
  }();
  return ok ? &tiles : nullptr;
}

inline bool Populate(std::span<uint8_t> alpha, const Tiles& tiles) {
  if (alpha.size() != 2048 * 2048) return false;
  constexpr unsigned left = (kFirstCell % 16) * 128, top = (kFirstCell / 16) * 128;
  for (unsigned y = 0; y < 128; ++y) {
    auto row = alpha.subspan((top + y) * 2048 + left, kCount * 128);
    if (std::any_of(row.begin(), row.end(), [](uint8_t a) { return a != 0; })) return false;
  }
  for (unsigned i = 0; i < kCount; ++i) {
    for (unsigned y = 0; y < 128; ++y) {
      for (unsigned x = 0; x < 128; ++x) {
        alpha[(top + y) * 2048 + left + i * 128 + x] =
            tiles[(i * kSide + y / 4) * kSide + x / 4];
      }
    }
  }
  return true;
}

struct Label {
  unsigned first, count;
  std::string_view text;
};

// The retail draw batch consists of aligned 48-byte state records followed by
// NUL-terminated text. Match a whole record only, never a substring in dialogue.
inline Label Match(std::string_view batch, size_t offset) {
  for (size_t p = 48; p <= offset && p < batch.size();) {
    size_t end = batch.find('\0', p);
    if (end == std::string_view::npos) end = batch.size();
    auto text = batch.substr(p, end - p);
    while (!text.empty() && text.front() == ' ') text.remove_prefix(1);
    while (!text.empty() && text.back() == ' ') text.remove_suffix(1);
    if (!text.empty() && text.data() == batch.data() + offset) {
      // MAIN uses "New" in the pause menu and "New Game" elsewhere.
      if (text == "New" || text == "NEW" || text == "New Game" ||
          text == "NEW GAME" || text == "New game") return {0, 3, text};
      if (text == "Game" || text == "GAME") return {1, 2, text};
      if (text == "Start" || text == "START") return {3, 2, text};
    }
    p = ((end + 4) & ~size_t(3)) + 48;
  }
  return {};
}

struct Run {
  Label label;
  float width;
  bool drawn = false;
};
inline thread_local uint32_t batch_start = 0;
inline thread_local Run* drawing = nullptr;
}  // namespace gta4::zh_menu
