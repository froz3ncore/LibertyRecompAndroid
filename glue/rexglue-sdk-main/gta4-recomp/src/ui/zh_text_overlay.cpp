#include "ui/zh_text_overlay.h"

#include <algorithm>
#include <cfloat>
#include <cmath>
#include <cstdint>

#include <imgui.h>
#include <rex/logging.h>
#include <rex/ui/image_decode.h>

namespace gta4::ui {

ZhTextOverlayDialog::ZhTextOverlayDialog(rex::ui::ImGuiDrawer* drawer,
                                         rex::ui::ImmediateDrawer* immediate,
                                         rex::ui::Window* window,
                                         ImFont* latin_font)
    : ImGuiDialog(drawer),
      drawer_(drawer),
      immediate_(immediate),
      window_(window),
      latin_font_(latin_font),
      pack_(gta4::zh_overlay::Pack::Load()) {
  if (drawer_ && pack_) {
    drawer_->RequestPaint();
  }
}

ZhTextOverlayDialog::~ZhTextOverlayDialog() {
  gta4::zh_overlay::FrameQueue::Instance().SetRendererReady(false);
}

bool ZhTextOverlayDialog::EnsureTextures() {
  if (textures_ready_) return true;
  if (textures_attempted_ || !pack_ || !immediate_ || !drawer_) return false;
  textures_attempted_ = true;

  const auto& pngs = pack_->pages_png();
  if (pngs.empty()) return false;

  page_textures_.reserve(pngs.size());
  for (size_t i = 0; i < pngs.size(); ++i) {
    int width = 0, height = 0;
    std::vector<uint8_t> rgba = rex::ui::DecodeImageRGBA(
        pngs[i].data(), pngs[i].size(), width, height, 4096, 4096);
    if (rgba.empty() || width <= 0 || height <= 0 ||
        static_cast<uint32_t>(width) != pack_->atlas_extent() ||
        static_cast<uint32_t>(height) != pack_->atlas_extent()) {
      REXLOG_ERROR("zh-overlay: failed to decode PNG page {} ({}x{})", i, width, height);
      page_textures_.clear();
      return false;
    }
    // Stored as 8-bit grayscale PNGs (g, g, g, 255); expand to straight-alpha
    // white mask (255, 255, 255, g) to match ImGui's vertex tinting blend.
    for (size_t p = 0; p + 3 < rgba.size(); p += 4) {
      const uint8_t alpha = rgba[p];
      rgba[p + 0] = 255;
      rgba[p + 1] = 255;
      rgba[p + 2] = 255;
      rgba[p + 3] = alpha;
    }
    auto tex = immediate_->CreateTexture(
        static_cast<uint32_t>(width), static_cast<uint32_t>(height),
        rex::ui::ImmediateTextureFilter::kLinear, false, rgba.data());
    if (!tex) {
      REXLOG_ERROR("zh-overlay: failed to upload GPU texture page {}", i);
      page_textures_.clear();
      return false;
    }
    page_textures_.push_back(std::move(tex));
  }

  textures_ready_ = true;
  gta4::zh_overlay::FrameQueue::Instance().SetRendererReady(
      true, drawer_->CreateRepaintRequester());
  REXLOG_INFO("zh-overlay: initialized {} native pages ({}px, {} glyphs, latin-ttf={})",
              page_textures_.size(), pack_->atlas_extent(), pack_->glyph_count(),
              latin_font_ != nullptr);
  return true;
}

void ZhTextOverlayDialog::OnDraw(ImGuiIO& io) {
  if (!EnsureTextures() || !window_) return;
  if (!(io.DisplaySize.x > 0.0f && io.DisplaySize.y > 0.0f)) return;

  const uint32_t presented_frame = window_->GetLastPresentedGuestFrame();
  if (!gta4::zh_overlay::FrameQueue::Instance().SnapshotForPresentedFrame(
          presented_frame, frame_items_)) {
    return;
  }

  const auto transform = window_->GetGuestOutputTransform();
  float out_x = 0.0f;
  float out_y = 0.0f;
  float out_w = io.DisplaySize.x;
  float out_h = io.DisplaySize.y;
  if (transform.IsValid()) {
    const float sx = io.DisplaySize.x / float(transform.host_render_target_width);
    const float sy = io.DisplaySize.y / float(transform.host_render_target_height);
    out_x = float(transform.output_x) * sx;
    out_y = float(transform.output_y) * sy;
    out_w = float(transform.output_width) * sx;
    out_h = float(transform.output_height) * sy;
  }
  if (!(out_w > 0.0f && out_h > 0.0f)) return;

  ImDrawList* draw = ImGui::GetBackgroundDrawList();
  if (!draw) return;

  draw->PushClipRect(ImVec2(out_x, out_y), ImVec2(out_x + out_w, out_y + out_h), true);
  ImFont* ascii_font = latin_font_ ? latin_font_ : ImGui::GetFont();

  for (const auto& item : frame_items_) {
    const float sx0 = out_x + item.x0 * out_w;
    const float sy0 = out_y + item.y0 * out_h;
    const float sx1 = out_x + item.x1 * out_w;
    const float sy1 = out_y + item.y1 * out_h;
    const float target_w = sx1 - sx0;
    const float target_h = sy1 - sy0;
    if (!(target_w > 0.5f && target_h > 0.5f)) continue;

    const float shadow_off = std::max(1.0f, target_h * 0.055f);
    bool pushed_item_clip = false;
    if (item.has_clip) {
      const float cx0 = std::max(out_x, out_x + item.clip_x0 * out_w);
      const float cy0 = std::max(out_y, out_y + item.clip_y0 * out_h);
      const float cx1 = std::min(out_x + out_w, out_x + item.clip_x1 * out_w);
      const float cy1 = std::min(out_y + out_h, out_y + item.clip_y1 * out_h);
      if (!(cx1 > cx0 && cy1 > cy0)) continue;
      if (sx1 + shadow_off <= cx0 || sx0 >= cx1 || sy1 + shadow_off <= cy0 || sy0 >= cy1) {
        continue;
      }
      draw->PushClipRect(ImVec2(cx0, cy0), ImVec2(cx1, cy1), true);
      pushed_item_clip = true;
    }
    const auto pop_item_clip = [&]() {
      if (pushed_item_clip) {
        draw->PopClipRect();
        pushed_item_clip = false;
      }
    };

    const uint32_t r = item.color_rgba & 0xFFu;
    const uint32_t g = (item.color_rgba >> 8) & 0xFFu;
    const uint32_t b = (item.color_rgba >> 16) & 0xFFu;
    const uint32_t a = (item.color_rgba >> 24) & 0xFFu;
    if (a == 0) {
      pop_item_clip();
      continue;
    }

    const float luminance = 0.299f * float(r) + 0.587f * float(g) + 0.114f * float(b);
    const bool draw_shadow = (luminance >= 64.0f && a >= 16);
    const ImU32 shadow_col =
        IM_COL32(0, 0, 0, static_cast<uint32_t>(std::clamp(float(a) * 0.75f, 0.0f, 255.0f)));

    if (item.kind == gta4::zh_overlay::OverlayItem::Kind::kChineseGlyph) {
      const auto* slot = pack_->slot(item.glyph_index);
      if (!slot || !slot->ink || slot->page >= page_textures_.size()) {
        pop_item_clip();
        continue;
      }
      const auto uv = pack_->GlyphUV(*slot);
      const ImTextureID tex_id =
          reinterpret_cast<ImTextureID>(page_textures_[slot->page].get());
      if (draw_shadow) {
        draw->AddImage(tex_id,
                       ImVec2(sx0 + shadow_off, sy0 + shadow_off),
                       ImVec2(sx1 + shadow_off, sy1 + shadow_off),
                       ImVec2(uv.u0, uv.v0), ImVec2(uv.u1, uv.v1), shadow_col);
      }
      draw->AddImage(tex_id, ImVec2(sx0, sy0), ImVec2(sx1, sy1),
                     ImVec2(uv.u0, uv.v0), ImVec2(uv.u1, uv.v1), item.color_rgba);
    } else if (item.kind == gta4::zh_overlay::OverlayItem::Kind::kAsciiRun &&
               !item.text.empty() && ascii_font) {
      float font_px = std::max(8.0f, target_h * 0.92f);
      ImVec2 sz = ascii_font->CalcTextSizeA(font_px, FLT_MAX, 0.0f, item.text.c_str());
      if (sz.x > target_w * 1.03f && sz.x > 1.0f) {
        font_px = std::max(6.0f, font_px * (target_w * 1.03f / sz.x));
        sz = ascii_font->CalcTextSizeA(font_px, FLT_MAX, 0.0f, item.text.c_str());
      }
      const float tx = sx0;
      const float ty = (sy0 + sy1 - sz.y) * 0.5f;
      if (draw_shadow) {
        draw->AddText(ascii_font, font_px, ImVec2(tx + shadow_off, ty + shadow_off),
                      shadow_col, item.text.c_str());
      }
      draw->AddText(ascii_font, font_px, ImVec2(tx, ty), item.color_rgba, item.text.c_str());
    }
    pop_item_clip();
  }

  draw->PopClipRect();
}

}  // namespace gta4::ui
