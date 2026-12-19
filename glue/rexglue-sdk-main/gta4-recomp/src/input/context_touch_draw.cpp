#include "input/context_touch_draw.h"

#include <algorithm>
#include <cfloat>
#include <cmath>
#include <cstdio>
#include <string_view>

namespace gta4::input {
namespace {

// Original line symbols in a 24-unit square. Match the active label because
// one control may represent a different action during melee or a phone call.
bool DrawActionSymbol(ImDrawList& draw, const ContextTouchControl& c, ImVec2 center,
                      float radius, ImU32 ink) {
  const float unit = radius / 16.0f;
  const float stroke = std::max(1.5f, unit * 2.0f);
  const auto p = [&](float x, float y) {
    return ImVec2(center.x + (x - 12) * unit, center.y + (y - 12) * unit);
  };
  const auto line = [&](float x, float y, float a, float b) {
    draw.AddLine(p(x,y), p(a,b), ink, stroke);
  };
  const auto ring = [&](float x, float y, float r) {
    draw.AddCircle(p(x,y), r * unit, ink, 24, stroke);
  };
  const auto dot = [&](float x, float y, float r) {
    draw.AddCircleFilled(p(x,y), r * unit, ink, 16);
  };
  const std::string_view s = c.label.data();
  if (s == "MOVE" || s == "STEER" || s == "LOOK") {
    return c.kind == ContextTouchControlKind::kMovementStick ||
           c.kind == ContextTouchControlKind::kRightStick;
  }
  if (s == "RUN" || s == "SPRINT" || s == "JUMP") {
    const bool jump = s == "JUMP";
    dot(15,4,2.5f);
    line(6,11,10,7); line(10,7,14,9); line(14,9,18,12); line(18,12,22,jump ? 5 : 9);
    line(14,9,10,15); line(10,15,16,17); line(16,17,17,jump ? 12 : 22);
    line(10,15,7,20); line(7,20,2,jump ? 16 : 20);
  } else if (s == "AIM" || s == "FREE AIM" || s == "FAST AIM" || s == "AIM AGAIN" ||
             s == "FOCUS" || s == "STEADY" || s == "PRECISE") {
    ring(12,12,8); line(12,1,12,7); line(12,17,12,23); line(1,12,7,12); line(17,12,23,12);
    if (s == "AIM" || s == "FOCUS" || s == "STEADY" || s == "PRECISE") dot(12,12,1.5f);
  } else if (s == "FIRE") {
    draw.AddRectFilled(p(5,6),p(22,11),ink,unit);
    draw.AddQuadFilled(p(6,10),p(12,10),p(9,20),p(3,20),ink);
    line(9,15,14,15); line(14,15,16,10);
  } else if (s == "RELOAD") {
    draw.PathArcTo(center, unit*8, -0.4f, 4.72f, 24);
    draw.PathStroke(ink, ImDrawFlags_None, stroke);
    draw.AddTriangleFilled(p(10,0),p(17,4),p(10,8),ink);
  } else if (s == "CROUCH" || s == "DUCK") {
    dot(14,6,2.3f);
    line(14,9,10,13); line(10,13,16,15); line(16,15,14,21);
    line(10,13,6,18); line(6,18,11,21);
    line(3,21,21,21);
  } else if (s == "COVER" || s == "EXIT COVER") {
    draw.AddRectFilled(p(4,4),p(9,21),ink,unit);
    dot(16,7,2.2f);
    line(16,10,15,16); line(15,16,12,21); line(15,16,19,21);
    if (s == "EXIT COVER") {
      line(15,12,22,12); line(19,9,22,12); line(19,15,22,12);
    }
  } else if (s == "WEAPON" || s == "NEXT WEAPON" || s == "PREV WEAPON" ||
             c.action == TouchAction::kWeaponWheel || c.action == TouchAction::kWeaponSelect) {
    draw.AddRectFilled(p(4,8),p(18,12),ink,unit);
    draw.AddQuadFilled(p(5,12),p(10,12),p(8,19),p(3,19),ink);
    if (s == "PREV WEAPON") {
      line(14,17,22,17); line(14,17,17,14); line(14,17,17,20);
    } else {
      line(13,17,21,17); line(21,17,18,14); line(21,17,18,20);
    }
  } else if (s == "ATTACK" || s == "PUNCH" || s == "SWING") {
    draw.AddRect(p(5,7),p(17,17),ink,unit*2,0,stroke);
    line(9,7,9,12); line(13,7,13,12);
    line(18,6,22,3); line(19,12,23,12); line(18,18,22,21);
  } else if (s == "KICK") {
    dot(8,5,2.2f);
    line(8,8,8,15); line(8,15,5,22);
    line(8,14,19,9); line(19,9,22,7);
    line(17,4,21,4); line(20,12,23,14);
  } else if (s == "BLOCK") {
    draw.AddQuad(p(5,4),p(19,4),p(18,14),p(6,14),ink,stroke);
    line(6,14,12,22); line(18,14,12,22); line(12,6,12,18);
  } else if (s == "THROW" || s == "DROP" || s == "ROTATE / DROP") {
    dot(19,6,2.4f);
    draw.PathArcTo(p(12,16), unit*9, 3.3f, 5.2f, 16);
    draw.PathStroke(ink, ImDrawFlags_None, stroke);
    line(16,4,20,4); line(20,4,20,8);
  } else if (s == "PICK UP" || s == "ACTION" || s == "PLACE" || s == "PLACE BALL" ||
             s == "PUT AWAY") {
    line(5,19,19,19); line(12,17,12,5);
    if (s == "PUT AWAY" || s == "PLACE" || s == "PLACE BALL") {
      line(7,12,12,17); line(17,12,12,17);
    } else {
      line(7,10,12,5); line(17,10,12,5);
    }
  } else if (s == "LIGHTS" || s == "LIGHT" || s == "WEAPON / LIGHTS") {
    draw.PathArcTo(p(11,12), unit*6, 1.57f, 4.71f, 16);
    draw.PathStroke(ink, ImDrawFlags_None, stroke);
    line(11,6,11,18);
    line(15,7,22,4); line(15,12,23,12); line(15,17,22,20);
  } else if (s == "RADIO +" || s == "RADIO -" || s == "NEXT RADIO" || s == "PREV RADIO") {
    dot(7,17,2.4f); dot(14,15,2.4f);
    line(9,17,9,6); line(16,15,16,4); line(9,6,16,4);
    line(18,17,23,17);
    if (s == "RADIO +" || s == "NEXT RADIO") line(20.5f,14.5f,20.5f,19.5f);
  } else if (s == "ZOOM IN" || s == "ZOOM +" || s == "ZOOM OUT" || s == "ZOOM -") {
    ring(10,10,6.5f); line(15,15,21,21);
    line(7,10,13,10);
    if (s == "ZOOM IN" || s == "ZOOM +") line(10,7,10,13);
  } else if (s == "ASCEND" || s == "HIGHER" || s == "THROTTLE UP") {
    line(3,6,21,6); line(12,6,12,20);
    line(7,14,12,9); line(17,14,12,9);
  } else if (s == "DESCEND" || s == "LOWER" || s == "THROTTLE DOWN") {
    line(3,20,21,20); line(12,4,12,16);
    line(7,11,12,16); line(17,11,12,16);
  } else if (s == "YAW L" || s == "YAW LEFT" || s == "ROTATE LEFT" ||
             s == "YAW R" || s == "YAW RIGHT" || s == "ROTATE RIGHT") {
    const bool left = s == "YAW L" || s == "YAW LEFT" || s == "ROTATE LEFT";
    draw.PathArcTo(center, unit*7.5f, left ? -0.3f : 0.4f, left ? 3.5f : 3.9f, 20);
    draw.PathStroke(ink, ImDrawFlags_None, stroke);
    if (left) {
      draw.AddTriangleFilled(p(3,9),p(9,5),p(9,13),ink);
    } else {
      draw.AddTriangleFilled(p(21,9),p(15,5),p(15,13),ink);
    }
  } else if (s == "DEPLOY") {
    draw.PathArcTo(p(12,12), unit*8, 3.14f, 6.28f, 20);
    draw.PathStroke(ink, ImDrawFlags_None, stroke);
    line(4,12,12,21); line(20,12,12,21); line(12,4,12,21);
  } else if (s == "DETACH") {
    line(4,4,20,20); line(20,4,4,20);
  } else if (s == "HURRY" || s == "SKIP TRIP" || s == "SKIP SHOT") {
    draw.AddTriangleFilled(p(4,6),p(12,12),p(4,18),ink);
    draw.AddTriangleFilled(p(12,6),p(20,12),p(12,18),ink);
  } else if (s == "PHONE") {
    draw.AddRect(p(6,2),p(18,22),ink,unit*2,0,stroke);
    line(10,5,14,5); dot(12,18,1.5f);
  } else if (s == "CAMERA" || s == "CAR CAM" || s == "FLIGHT CAM" || s == "VIEW") {
    draw.AddRect(p(2,6),p(22,20),ink,unit*2,0,stroke);
    ring(12,13,4); line(8,3,16,3);
  } else if (s == "LOOK BACK") {
    line(2,12,8,6); line(8,6,16,6); line(16,6,22,12);
    line(2,12,8,18); line(8,18,16,18); line(16,18,22,12); dot(12,12,3.5f);
  } else if (s == "ENTER" || s == "EXIT" || s == "EXIT TAXI" || s == "LEAVE") {
    line(4,8,4,3); line(4,3,15,3); line(15,3,15,8);
    line(4,16,4,21); line(4,21,15,21); line(15,21,15,16);
    const bool out = s == "EXIT" || s == "EXIT TAXI" || s == "LEAVE";
    const float tip = out ? 22 : 2, tail = out ? 17 : 7;
    line(2,12,22,12); line(tail,7,tip,12); line(tail,17,tip,12);
  } else if (s == "THROTTLE" || s == "GAS" || s == "BRAKE" || s == "L BRAKE" || s == "R BRAKE") {
    const float sign = (s == "THROTTLE" || s == "GAS") ? -1 : 1;
    for (float y : {8.0f, 16.0f}) {
      line(4,y-sign*3,12,y+sign*3); line(12,y+sign*3,20,y-sign*3);
    }
  } else if (s == "HANDBRAKE" || s == "HANDBRK") {
    ring(12,12,8); line(12,7,12,13); dot(12,16,1.3f);
    line(1,7,1,17); line(23,7,23,17);
  } else if (s == "HORN") {
    draw.AddRectFilled(p(2,9),p(8,15),ink);
    draw.AddTriangleFilled(p(4,12),p(14,4),p(14,20),ink);
    line(17,8,21,5); line(18,12,23,12); line(17,16,21,19);
  } else if (s == "SELECT" || s == "ACCEPT" || s == "CONFIRM" || s == "PLAY" ||
             s == "READY" || s == "CONTINUE") {
    line(3,12,9,18); line(9,18,21,5);
  } else if (s == "BACK" || s == "CANCEL" || s == "DELETE") {
    line(10,3,2,11); line(2,11,10,19); line(2,11,20,11); line(20,11,20,19);
  } else if (s == "LEFT" || s == "RIGHT" || s == "UP" || s == "DOWN" ||
             s == "STEER LEFT" || s == "STEER RIGHT" ||
             s == "TARGET LEFT" || s == "TARGET RIGHT") {
    const bool is_left = s == "LEFT" || s == "STEER LEFT" || s == "TARGET LEFT";
    const bool is_right = s == "RIGHT" || s == "STEER RIGHT" || s == "TARGET RIGHT";
    const float x = is_left ? -1 : is_right ? 1 : 0;
    const float y = s == "UP" ? -1 : s == "DOWN" ? 1 : 0;
    draw.AddTriangleFilled(p(12+9*x,12+9*y),p(12-6*x+8*y,12-6*y-8*x),
                           p(12-6*x-8*y,12-6*y+8*x),ink);
  } else {
    return false;
  }
  return true;
}

void DrawContextTouchLayer(ImDrawList* draw, ImFont* font, float font_size,
                             const ContextTouchLayout& layout, const ContextTouchOverlaySnapshot* input, float fade_alpha,
                             float logical_width, float logical_height,
                             ContextTouchIconResolver resolver, void* icon_context) {
  if (!draw || !font || !std::isfinite(font_size) || font_size <= 0.0f ||
      layout.mode == ContextTouchMode::kFrontend ||
      layout.mode == ContextTouchMode::kMap) return;
  const auto transform = BuildContextTouchOverlayTransform(layout.viewport,
                                                          logical_width, logical_height);
  if (!transform.valid) return;
  const float radius_scale = std::min(transform.scale_x, transform.scale_y);
  const float opacity = std::clamp(layout.opacity, 0.2f, 1.0f) *
                        std::clamp(fade_alpha, 0.0f, 1.0f);
  if (!std::isfinite(opacity) || opacity <= 0.0f) return;
  const auto color = [opacity](int r, int g, int b, float alpha) {
    return IM_COL32(r, g, b, static_cast<int>(std::clamp(alpha * opacity, 0.0f, 255.0f)));
  };
  const auto point = [&](float x, float y) {
    return ImVec2(transform.offset_x + x * transform.scale_x,
                  transform.offset_y + y * transform.scale_y);
  };
  for (size_t i = 0; i < layout.control_count; ++i) {
    const auto& control = layout.controls[i];
    if (!control.visible || control.native_hud || control.kind == ContextTouchControlKind::kLookSurface) continue;
    const bool invisible_stick = control.kind == ContextTouchControlKind::kMovementStick &&
        input && input->invisible_stick && !input->editor && !layout.phone_visible;
    if (invisible_stick && !input->movement_owned) continue;
    const float button_alpha =
        (invisible_stick ? 0.35f : 1.0f) *
        (std::isfinite(control.opacity_scale) ? std::clamp(control.opacity_scale, 0.25f, 1.0f) : 1.0f);
    const auto bcolor = [opacity, button_alpha](int r, int g, int b, float alpha) {
      return IM_COL32(r, g, b,
                      static_cast<int>(std::clamp(alpha * opacity * button_alpha, 0.0f, 255.0f)));
    };
    const ImVec2 center = control.kind == ContextTouchControlKind::kMovementStick && (input && input->movement_owned)
        ? point((input ? input->movement_origin_x : 0.0f), (input ? input->movement_origin_y : 0.0f))
        : point(control.center_x, control.center_y);
    const float radius = control.radius * radius_scale;
    if (!std::isfinite(radius) || radius <= 0.0f) continue;
    const uint8_t state = input ? input->active[i] : 0;
    const bool active = state != 0;
    const bool aim_locked = state == 2;
    const bool selected = input && input->editor && input->editor_selected != TouchAction::kNone &&
                          control.action == input->editor_selected;
    const auto localized_label = [&](ImVec2 at, float width) {
      if (!resolver || !control.label[0]) return false;
      // Match the particular label, since a single action can mean e.g.
      // "fire", "punch" or "attack" depending on the current mode.
      char key[32];
      std::snprintf(key, sizeof(key), "#%s", control.label.data());
      ContextTouchIcon label;
      if (!resolver(icon_context, key, &label) || !label.texture) {
        if ((control.action != TouchAction::kWeaponSelect && control.action != TouchAction::kWeaponWheel) ||
            !resolver(icon_context, "#WEAPON", &label) || !label.texture) return false;
      }
      const float h = width * 0.25f, w = width * 0.5f;
      draw->AddImage(label.texture, ImVec2(at.x - w, at.y - h), ImVec2(at.x + w, at.y + h),
                     label.uv_min, label.uv_max, bcolor(255, 255, 255, 255.0f));
      return true;
    };
    if (control.kind == ContextTouchControlKind::kActivitySurface) {
      const auto lo = point(control.minimum_x, control.minimum_y);
      const auto hi = point(control.maximum_x, control.maximum_y);
      const float rounding = radius * 0.18f;
      draw->AddRectFilled(lo, hi, color(10, 10, 10, active ? 140.0f : 85.0f), rounding);
      draw->AddRect(lo, hi, color(255, 255, 255, active ? 225.0f : 105.0f), rounding);
      const float label_size = std::min(font_size, radius * 0.22f);
      const float width = std::min(hi.x - lo.x, radius * 0.64f);
      if (!localized_label(ImVec2(center.x, lo.y + rounding + width * 0.25f), width)) {
        const auto size = font->CalcTextSizeA(label_size, FLT_MAX, 0.0f, control.label.data());
        draw->AddText(font, label_size, ImVec2(center.x - size.x * 0.5f, lo.y + rounding),
                      color(255, 255, 255, 245.0f), control.label.data());
      }
      using G = TouchActivityGesture;
      const auto gesture = control.activity_gesture;
      const bool circular = gesture == G::kCircleRight;
      const bool horizontal = gesture == G::kAlternatingHorizontal || gesture == G::kHorizontalLeft;
      const bool vertical = gesture == G::kStrokeRight || gesture == G::kAlternatingVertical;
      const float length = radius * 0.55f, tip = radius * 0.15f;
      if (circular) {
        draw->AddCircle(center, length, color(255,255,255,160.0f), 32, 2.0f);
        draw->AddTriangleFilled(ImVec2(center.x + length, center.y + tip),
            ImVec2(center.x + length - tip, center.y - tip),
            ImVec2(center.x + length + tip, center.y - tip), color(255,255,255,200.0f));
      } else if (horizontal || vertical) {
        const ImVec2 a(center.x - (horizontal ? length : 0.0f), center.y - (vertical ? length : 0.0f));
        const ImVec2 b(center.x + (horizontal ? length : 0.0f), center.y + (vertical ? length : 0.0f));
        draw->AddLine(a, b, color(255,255,255,150.0f), 2.0f);
        if (horizontal) {
          draw->AddTriangleFilled(a, ImVec2(a.x+tip,a.y-tip), ImVec2(a.x+tip,a.y+tip), color(255,255,255,190.0f));
          draw->AddTriangleFilled(b, ImVec2(b.x-tip,b.y-tip), ImVec2(b.x-tip,b.y+tip), color(255,255,255,190.0f));
        } else {
          draw->AddTriangleFilled(a, ImVec2(a.x-tip,a.y+tip), ImVec2(a.x+tip,a.y+tip), color(255,255,255,190.0f));
          draw->AddTriangleFilled(b, ImVec2(b.x-tip,b.y-tip), ImVec2(b.x+tip,b.y-tip), color(255,255,255,190.0f));
        }
      } else {
        draw->AddCircle(center, length, color(255,255,255,120.0f), 24, 1.0f);
        draw->AddCircleFilled(center, tip, color(255,255,255,180.0f), 16);
      }
      continue;
    }
    draw->AddCircleFilled(center, radius,
                          aim_locked ? bcolor(245, 178, 36, 255.0f)
                          : active   ? bcolor(236, 135, 42, 255.0f)
                                     : bcolor(12, 18, 27, 210.0f), 48);
    draw->AddCircle(center, radius,
                    selected     ? color(64, 216, 255, 255.0f)
                    : aim_locked ? color(255, 232, 128, 255.0f)
                                 : bcolor(255, 255, 255, 255.0f), 48,
                    std::max(selected || aim_locked ? 2.5f : 1.0f, radius * 0.03f));
    if (aim_locked) {
      draw->AddCircle(center, radius * 1.12f, color(255, 214, 72, 220.0f), 48,
                      std::max(1.5f, radius * 0.035f));
    }
    if (control.kind == ContextTouchControlKind::kMovementStick || control.kind == ContextTouchControlKind::kRightStick) {
      const bool right = control.kind == ContextTouchControlKind::kRightStick;
      const float x = std::clamp(right ? (input ? input->right_x : 0.0f) : (input ? input->movement_x : 0.0f), -255.0f, 255.0f) / 255.0f;
      const float y = std::clamp(right ? (input ? input->right_y : 0.0f) : (input ? input->movement_y : 0.0f), -255.0f, 255.0f) / 255.0f;
      draw->AddCircleFilled(ImVec2(center.x + x * radius * 0.55f,
                                  center.y + y * radius * 0.55f),
                            radius * 0.34f, bcolor(255, 255, 255, 210.0f), 32);
    }
    if (control.action == TouchAction::kSteerLeft || control.action == TouchAction::kSteerRight) {
      const float dx = (control.action == TouchAction::kSteerLeft ? -0.48f : 0.48f) * radius;
      const float dy = 0.48f * radius;
      draw->AddTriangleFilled(ImVec2(center.x + dx, center.y),
                              ImVec2(center.x - dx * 0.65f, center.y - dy),
                              ImVec2(center.x - dx * 0.65f, center.y + dy), bcolor(255,255,255,245.0f));
      continue;
    }
    ContextTouchIcon icon;
    bool has_icon = false;
    if (resolver && control.icon_id[0]) {
      has_icon = resolver(icon_context, control.icon_id.data(), &icon) && icon.texture &&
                 std::isfinite(icon.aspect) && icon.aspect > 0.0f;
    }
    if (has_icon) {
      const float bound = radius * 0.62f;
      const float half_width = icon.aspect >= 1.0f ? bound : bound * icon.aspect;
      const float half_height = icon.aspect >= 1.0f ? bound / icon.aspect : bound;
      draw->AddImage(icon.texture, ImVec2(center.x - half_width, center.y - half_height),
                     ImVec2(center.x + half_width, center.y + half_height), icon.uv_min,
                     icon.uv_max, bcolor(255, 255, 255, 255.0f));
    } else if (input && input->symbols && !input->editor &&
               DrawActionSymbol(*draw, control, center, radius, bcolor(255,255,255,255.0f))) {
      continue;
    } else if (control.label[0] && !localized_label(center, radius * 1.88f)) {
      const ImVec2 natural = font->CalcTextSizeA(font_size, FLT_MAX, 0.0f, control.label.data());
      const float fitted_size = natural.x > 0.0f
          ? std::min(font_size, font_size * radius * 1.55f / natural.x) : font_size;
      const ImVec2 size = font->CalcTextSizeA(fitted_size, FLT_MAX, 0.0f, control.label.data());
      draw->AddText(font, fitted_size, ImVec2(center.x - size.x * 0.5f, center.y - size.y * 0.5f),
                     bcolor(255, 255, 255, 255.0f), control.label.data());
    }
  }
}

}  // namespace

void DrawContextTouchOverlay(ImDrawList* draw, ImFont* font, float font_size,
                             const ContextTouchOverlaySnapshot& snapshot,
                             float logical_width, float logical_height,
                             ContextTouchIconResolver resolver, void* icon_context) {
  if (!snapshot.visible) return;
  if (snapshot.outgoing_layout && snapshot.outgoing_alpha > 0.0f)
    DrawContextTouchLayer(draw, font, font_size, *snapshot.outgoing_layout, nullptr,
        snapshot.fade_alpha * snapshot.outgoing_alpha, logical_width, logical_height, resolver, icon_context);
  DrawContextTouchLayer(draw, font, font_size, snapshot.layout, &snapshot,
      snapshot.fade_alpha * snapshot.layout_alpha, logical_width, logical_height, resolver, icon_context);
}
}  // namespace gta4::input
