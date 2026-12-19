#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <utility>

namespace gta4::input {

// Convert distances in the same space as the layout (host or game output)
// to the 720-high reference. The existing quantizer handles frame time.
inline double TouchLookScale(double height, bool normalize) {
  return normalize && std::isfinite(height) && height > 0 ? 720.0 / height : 1.0;
}

struct TouchWalkFilter {
  double x = 0, y = 0;

  void Update(int32_t& dx, int32_t& dy, double dt, int milliseconds, bool held) {
    if (!held || milliseconds <= 0 || !std::isfinite(dt) || dt <= 0 || dt > 0.25 ||
        (!dx && !dy)) {
      x = held ? dx : 0;
      y = held ? dy : 0;
      return;
    }
    const double weight = -std::expm1(-1000.0 * dt / milliseconds);
    x += (dx - x) * weight;
    y += (dy - y) * weight;
    dx = static_cast<int32_t>(std::lround(x));
    dy = static_cast<int32_t>(std::lround(y));
  }
};

// Integrate angular velocity in screen coordinates. Keep the sensor sample
// clock independent of the render rate, and drop discontinuities after resume.
struct TouchGyro {
  double dx = 0, dy = 0;
  double filtered_x = 0, filtered_y = 0;
  int64_t timestamp = 0;
  int rotation = -1;

  void Sample(double x, double y, int orientation, int64_t ns, double gain) {
    if (!std::isfinite(x) || !std::isfinite(y) || !std::isfinite(gain) ||
        orientation < 0 || orientation > 3 || ns <= 0) {
      *this = {};
      return;
    }
    const double dt = (ns - timestamp) * 1.e-9;
    if (!timestamp || dt <= 0 || dt > 0.1 || rotation != orientation) {
      *this = {};
      rotation = orientation;
      timestamp = ns;
      return;
    }
    timestamp = ns;
    if (orientation == 1) { std::swap(x,y); x = -x; }
    if (orientation == 2) { x = -x; y = -y; }
    if (orientation == 3) { std::swap(x,y); y = -y; }
    const double blend = -std::expm1(-dt / 0.03);
    const auto rate = [](double v) { return std::abs(v) < 0.012 ? 0.0 : std::clamp(v,-8.0,8.0); };
    filtered_x += (rate(-y) - filtered_x) * blend;
    filtered_y += (rate(-x) - filtered_y) * blend;
    const double scale = 720.0 * dt * std::clamp(gain, 0.1, 3.0);
    dx = std::clamp(dx + scale * filtered_x, -120.0, 120.0);
    dy = std::clamp(dy + scale * filtered_y, -120.0, 120.0);
  }
};

}  // namespace gta4::input
