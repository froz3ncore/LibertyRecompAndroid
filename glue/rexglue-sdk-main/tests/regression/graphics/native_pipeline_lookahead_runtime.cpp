#include "../../../src/graphics/gta4_native/native_pipeline_lookahead.h"

#include <cassert>
#include <cstdio>
#include <vector>

int main() {
  using rex::graphics::gta4_native::NativePipelineLookahead;
  const auto run = [] { return false; };

  {
    NativePipelineLookahead lookahead;
    std::vector<size_t> selected;
    const auto result = lookahead.PrepareFrame(4096, run, [](size_t i) { return i + 1; },
        [&](size_t i) { selected.push_back(i); return true; });
    assert(result.attempted == NativePipelineLookahead::kMaxAttempts);
    assert(result.ready == selected.size());
    assert(selected[0] == 0 && selected[1] == 2048 && selected[2] == 1024);
  }
  {
    NativePipelineLookahead lookahead;
    bool job_ready = false;
    const auto probe = [](size_t) { return uint64_t(25); };
    const auto prepare = [&](size_t) { return job_ready; };
    const auto pending = lookahead.PrepareFrame(100, run, probe, prepare);
    assert(pending.attempted == 1 && pending.ready == 0);
    job_ready = true;
    assert(lookahead.PrepareFrame(100, run, probe, prepare).ready == 1);
    assert(lookahead.PrepareFrame(100, run, probe, prepare).attempted == 0);
    assert(lookahead.PrepareFrame(100, run, [](size_t) { return uint64_t(26); }, prepare).ready == 1);
  }
  {
    NativePipelineLookahead lookahead;
    bool expired = false;
    const auto result = lookahead.PrepareFrame(100, [&] { return expired; },
        [&](size_t) { expired = true; return uint64_t(1); }, [](size_t) { return true; });
    assert(result.attempted == 0);
  }
  {
    NativePipelineLookahead lookahead;
    size_t probes = 0;
    const auto probe = [&](size_t i) { assert(i < 3); ++probes; return i + 1; };
    assert(lookahead.PrepareFrame(3, run, probe, [](size_t) { return false; }).attempted == 3);
    assert(probes == 3);
    probes = 0;
    const auto reject = [&](size_t) { ++probes; return uint64_t(0); };
    assert(lookahead.PrepareFrame(4096, run, reject, [](size_t) { return false; }).attempted == 0);
    assert(probes == NativePipelineLookahead::kMaxProbes);
  }
  std::puts("PASS recorder lookahead order, deadline, limits, deduplication and retry");
}
