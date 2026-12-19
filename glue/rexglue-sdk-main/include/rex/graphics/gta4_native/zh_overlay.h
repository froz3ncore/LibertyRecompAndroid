#pragma once

// Host swapchain overlay pack + frame-synchronized capture queue for zh_full.
//
// Reads ZHOV0001 generated alongside zh_data.bin (contains full-resolution
// un-shrunk fonts.xtd glyphs + 34px custom frontend Hanzi packed into 2048px
// grayscale PNG pages) and transports per-frame text runs from the guest text
// hooks to the Host Swapchain ImGui/ImmediateDrawer overlay.

#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <functional>
#include <mutex>
#include <new>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

namespace gta4::zh_overlay {

inline constexpr uint32_t kMaxGlyphs = 8192;
inline constexpr uint32_t kMaxPages = 8;

struct OverlayHeader {
  char magic[8];
  uint32_t glyph_count;
  uint32_t cell_size;
  uint32_t active_size;
  uint32_t page_count;
  uint32_t atlas_extent;
  uint32_t reserved;
};
static_assert(sizeof(OverlayHeader) == 32);

struct OverlaySlot {
  uint16_t px;
  uint16_t py;
  uint8_t page;
  uint8_t ink;
};
static_assert(sizeof(OverlaySlot) == 6);

struct AtlasUV {
  float u0, v0, u1, v1;
};

class Pack {
 public:
  static std::string ResolveDefaultPath() {
    if (const char* env = std::getenv("LIBERTY_ZH_OVERLAY"); env && *env) {
      return std::string(env);
    }
    if (const char* full = std::getenv("LIBERTY_ZH_FULL"); full && *full) {
      std::error_code ec;
      const auto sibling = std::filesystem::path(full).parent_path() / "zh_overlay.bin";
      if (std::filesystem::is_regular_file(sibling, ec)) {
        return sibling.string();
      }
    }
    if (const char* res = std::getenv("REX_RESOURCES_DIR"); res && *res) {
      std::error_code ec;
      const auto candidate = std::filesystem::path(res) / "zh_overlay.bin";
      if (std::filesystem::is_regular_file(candidate, ec)) {
        return candidate.string();
      }
    }
    return {};
  }

  static const Pack* Load() {
    static const Pack* instance = []() -> Pack* {
      // Only enable when full Chinese mode is active via LIBERTY_ZH_FULL or an
      // explicit LIBERTY_ZH_OVERLAY override.
      const char* explicit_ov = std::getenv("LIBERTY_ZH_OVERLAY");
      const char* full_env = std::getenv("LIBERTY_ZH_FULL");
      if ((!explicit_ov || !*explicit_ov) && (!full_env || !*full_env)) {
        return nullptr;
      }
      const std::string path = ResolveDefaultPath();
      if (path.empty()) {
        return nullptr;
      }
      return LoadFromFile(path);
    }();
    return instance;
  }

  static Pack* LoadFromFile(const std::string& path) {
    std::ifstream in(path, std::ios::binary | std::ios::ate);
    if (!in) return nullptr;
    const auto size = in.tellg();
    if (size <= std::streampos(sizeof(OverlayHeader))) return nullptr;
    std::vector<uint8_t> bytes(static_cast<size_t>(size));
    in.seekg(0);
    if (!in.read(reinterpret_cast<char*>(bytes.data()), bytes.size())) return nullptr;
    auto* pack = new (std::nothrow) Pack();
    if (!pack || !pack->Parse(bytes.data(), bytes.size())) {
      delete pack;
      return nullptr;
    }
    return pack;
  }

  bool Parse(const uint8_t* raw, size_t size) {
    if (!raw || size < sizeof(OverlayHeader)) return false;
    OverlayHeader h{};
    std::memcpy(&h, raw, sizeof(h));
    if (std::memcmp(h.magic, "ZHOV0001", 8) != 0) return false;
    if (!h.glyph_count || h.glyph_count > kMaxGlyphs || !h.page_count ||
        h.page_count > kMaxPages || !h.atlas_extent || !h.active_size ||
        h.active_size > h.cell_size) {
      return false;
    }
    const size_t slots_bytes = size_t(h.glyph_count) * sizeof(OverlaySlot);
    if (size < sizeof(OverlayHeader) + slots_bytes) return false;

    size_t off = sizeof(OverlayHeader);
    slots_.resize(h.glyph_count);
    std::memcpy(slots_.data(), raw + off, slots_bytes);
    off += slots_bytes;

    for (const OverlaySlot& s : slots_) {
      if (s.ink && (s.page >= h.page_count || uint32_t(s.px) + h.active_size > h.atlas_extent ||
                    uint32_t(s.py) + h.active_size > h.atlas_extent)) {
        return false;
      }
    }

    pages_png_.clear();
    pages_png_.reserve(h.page_count);
    for (uint32_t i = 0; i < h.page_count; ++i) {
      if (off + sizeof(uint32_t) > size) return false;
      uint32_t png_len = 0;
      std::memcpy(&png_len, raw + off, sizeof(png_len));
      off += sizeof(png_len);
      if (!png_len || off + png_len > size) return false;
      pages_png_.emplace_back(raw + off, raw + off + png_len);
      off += png_len;
    }
    if (off != size) return false;

    cell_size_ = h.cell_size;
    active_size_ = h.active_size;
    atlas_extent_ = h.atlas_extent;
    return true;
  }

  const OverlaySlot* slot(unsigned index) const {
    return index < slots_.size() ? &slots_[index] : nullptr;
  }

  AtlasUV GlyphUV(const OverlaySlot& s) const {
    const float inv = 1.0f / float(atlas_extent_);
    return {
        float(s.px) * inv,
        float(s.py) * inv,
        float(s.px + active_size_) * inv,
        float(s.py + active_size_) * inv,
    };
  }

  uint32_t glyph_count() const { return static_cast<uint32_t>(slots_.size()); }
  uint32_t cell_size() const { return cell_size_; }
  uint32_t active_size() const { return active_size_; }
  uint32_t atlas_extent() const { return atlas_extent_; }
  const std::vector<std::vector<uint8_t>>& pages_png() const { return pages_png_; }

 private:
  std::vector<OverlaySlot> slots_;
  std::vector<std::vector<uint8_t>> pages_png_;
  uint32_t cell_size_ = 42;
  uint32_t active_size_ = 40;
  uint32_t atlas_extent_ = 2048;
};

struct OverlayItem {
  enum class Kind : uint8_t {
    kChineseGlyph = 0,
    kAsciiRun = 1,
  };
  Kind kind = Kind::kChineseGlyph;
  float x0 = 0.0f;
  float y0 = 0.0f;
  float x1 = 0.0f;
  float y1 = 0.0f;
  // Packed RGBA8 in ImGui IM_COL32 byte order: R | (G<<8) | (B<<16) | (A<<24).
  uint32_t color_rgba = 0xFFFFFFFFu;
  uint32_t glyph_index = 0;
  bool subtitle = false;
  bool has_clip = false;
  float clip_x0 = 0.0f;
  float clip_y0 = 0.0f;
  float clip_x1 = 1.0f;
  float clip_y1 = 1.0f;
  std::string text;
};

// Frame-keyed transport from the guest batch renderer to the UI presenter thread.
class FrameQueue {
 public:
  static constexpr size_t kRingSize = 32;
  static constexpr size_t kMaxItemsPerFrame = 4096;

  static FrameQueue& Instance() {
    static FrameQueue instance;
    return instance;
  }

  void SetRendererReady(bool ready, std::function<void()> request_repaint = {}) {
    {
      std::lock_guard<std::mutex> lock(mutex_);
      repaint_cb_ = std::move(request_repaint);
      if (!ready) {
        pending_.clear();
        for (auto& slot : ring_) {
          slot.valid = false;
          slot.frame = 0;
          slot.items.clear();
        }
        last_had_items_ = false;
      }
    }
    renderer_ready_.store(ready, std::memory_order_release);
  }

  bool IsRendererReady() const {
    return renderer_ready_.load(std::memory_order_acquire);
  }

  void AppendPending(const std::vector<OverlayItem>& items) {
    if (items.empty() || !renderer_ready_.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(mutex_);
    if (pending_.size() >= kMaxItemsPerFrame) return;
    const size_t room = std::min(items.size(), kMaxItemsPerFrame - pending_.size());
    pending_.insert(pending_.end(), items.begin(), items.begin() + room);
  }

  void CommitFrame(uint32_t submitted_frame) {
    std::function<void()> wake;
    bool notify = false;
    {
      std::lock_guard<std::mutex> lock(mutex_);
      Slot& slot = ring_[submitted_frame % kRingSize];
      slot.frame = submitted_frame;
      slot.valid = true;
      slot.items.swap(pending_);
      pending_.clear();

      const bool has_items = !slot.items.empty();
      if (has_items || last_had_items_) {
        notify = true;
        wake = repaint_cb_;
      }
      last_had_items_ = has_items;
    }
    if (notify && wake) {
      wake();
    }
  }

  bool SnapshotForPresentedFrame(uint32_t presented_frame,
                                 std::vector<OverlayItem>& out) const {
    out.clear();
    if (!presented_frame || !renderer_ready_.load(std::memory_order_acquire)) {
      return false;
    }
    std::lock_guard<std::mutex> lock(mutex_);
    const Slot& exact = ring_[presented_frame % kRingSize];
    if (exact.valid && exact.frame == presented_frame) {
      out = exact.items;
      return !out.empty();
    }
    // Brief tolerance for startup / dropped present indices: pick closest frame
    // strictly at or before presented_frame within 4 frames.
    const Slot* best = nullptr;
    uint32_t best_dist = 5;
    for (const Slot& s : ring_) {
      if (!s.valid || s.frame > presented_frame) continue;
      const uint32_t dist = presented_frame - s.frame;
      if (dist < best_dist) {
        best_dist = dist;
        best = &s;
      }
    }
    if (best) {
      out = best->items;
    }
    return !out.empty();
  }

 private:
  struct Slot {
    uint32_t frame = 0;
    bool valid = false;
    std::vector<OverlayItem> items;
  };

  mutable std::mutex mutex_;
  std::atomic<bool> renderer_ready_{false};
  std::vector<OverlayItem> pending_;
  std::array<Slot, kRingSize> ring_{};
  bool last_had_items_ = false;
  std::function<void()> repaint_cb_;
};

// Converts GTA IV big-endian ARGB32 (0xAARRGGBB) to ImGui IM_COL32 (RGBA8 LE).
inline uint32_t ArgbToImCol32(uint32_t argb) {
  const uint32_t a = (argb >> 24) & 0xFFu;
  const uint32_t r = (argb >> 16) & 0xFFu;
  const uint32_t g = (argb >> 8) & 0xFFu;
  const uint32_t b = argb & 0xFFu;
  return r | (g << 8) | (b << 16) | (a << 24);
}

// Applies an inline GTA IV color command (~r~, ~g~, ~b~, ~y~, ~o~, ~p~, ~w~, ~s~, ~h~).
// Returns updated IM_COL32 preserving current alpha.
inline uint32_t ApplyColorTag(std::string_view tag, uint32_t current_rgba, uint32_t base_rgba) {
  if (tag.size() < 3 || tag.front() != '~' || tag.back() != '~') return current_rgba;
  const std::string_view body = tag.substr(1, tag.size() - 2);
  const uint32_t alpha = current_rgba & 0xFF000000u;
  auto rgb = [alpha](uint32_t r, uint32_t g, uint32_t b) {
    return (r & 0xFFu) | ((g & 0xFFu) << 8) | ((b & 0xFFu) << 16) | alpha;
  };
  if (body == "s" || body == "S") return (base_rgba & 0x00FFFFFFu) | alpha;
  if (body == "r" || body == "R") return rgb(224, 50, 50);
  if (body == "g" || body == "G") return rgb(93, 182, 110);
  if (body == "b" || body == "B") return rgb(93, 182, 229);
  if (body == "y" || body == "Y") return rgb(240, 200, 80);
  if (body == "o" || body == "O") return rgb(235, 130, 45);
  if (body == "p" || body == "P") return rgb(170, 115, 215);
  if (body == "w" || body == "W" || body == "h" || body == "H") return rgb(240, 240, 240);
  if (body == "l" || body == "L") return rgb(20, 20, 20);
  return current_rgba;
}

}  // namespace gta4::zh_overlay
