#include <cassert>
#include <cmath>
#include <cstdio>

#include "hitch_ring.h"
#include "native_reflection_registry.h"

int main() {
  using namespace rex::graphics::gta4_native;

  // 1. Hitch ring threshold, 16-item wraparound, chronological order, max, reset.
  {
    FrameHitchRing ring;
    assert(ring.Size() == 0);
    assert(ring.TotalCount() == 0);

    FrameHitchRecord fast{};
    fast.frame = 1;
    fast.interval_ms = 33.3;
    assert(!ring.Record(fast, 50.0));
    assert(!ring.Record(fast, 0.0));  // disabled
    assert(ring.Size() == 0);

    for (uint64_t f = 1; f <= 20; ++f) {
      FrameHitchRecord rec{};
      rec.frame = f * 10;
      rec.interval_ms = 50.0 + double(f);
      rec.gpu_ms = 12.5;
      rec.pipeline_creates = uint32_t(f % 3);
      assert(ring.Record(rec, 50.0));
    }
    assert(ring.TotalCount() == 20);
    assert(ring.Size() == FrameHitchRing::kCapacity);
    assert(std::fabs(ring.MaxIntervalMs() - 70.0) < 1e-6);

    const auto snap = ring.SnapshotChronological();
    assert(snap.size() == 16);
    assert(snap.front().frame == 50);   // f=5
    assert(snap.back().frame == 200);   // f=20
    for (size_t i = 1; i < snap.size(); ++i) {
      assert(snap[i].frame > snap[i - 1].frame);
    }

    ring.Reset();
    assert(ring.Size() == 0 && ring.TotalCount() == 0 && ring.MaxIntervalMs() == 0.0);
  }

  // 2. Reflection storage mip clamping for original, half, and quarter extents.
  {
    NativeReflectionTarget orig{};
    orig.logical_width = 128;
    orig.logical_height = 128;
    orig.physical_width = 128;
    orig.physical_height = 128;
    assert(GetNativeReflectionStorageMipLevelCount(orig, 8) == 8);
    assert(GetNativeReflectionStorageMipLevelCount(orig, 1) == 1);

    NativeReflectionTarget half = orig;
    half.physical_width = 64;
    half.physical_height = 64;
    assert(GetNativeReflectionStorageMipLevelCount(half, 8) == 7);
    assert(GetNativeReflectionStorageMipLevelCount(half, 5) == 5);

    NativeReflectionTarget quarter = orig;
    quarter.physical_width = 32;
    quarter.physical_height = 32;
    assert(GetNativeReflectionStorageMipLevelCount(quarter, 8) == 6);
    assert(GetNativeReflectionStorageMipLevelCount(quarter, 1) == 1);

    NativeReflectionTarget upscaled = orig;
    upscaled.physical_width = 1024;
    upscaled.physical_height = 1024;
    assert(GetNativeReflectionStorageMipLevelCount(upscaled, 8) == 8);
  }

  std::puts("PASS hitch ring diagnostics and downscaled reflection mip clamping");
  return 0;
}
