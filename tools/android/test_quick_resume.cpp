// g++ -std=c++20 -pthread tools/android/test_quick_resume.cpp -o test_quick_resume
#include "../../glue/rexglue-sdk-main/gta4-recomp/src/android/quick_resume.h"

#include <cassert>
#include <future>
#include <thread>

using namespace std::chrono_literals;
using gta4::quick_resume::Gate;

int main() {
  Gate gate;
  assert(!gate.BeginCheck());
  assert(!gate.Park([] { assert(false); }));
  gate.Background();
  auto stale = gate.BeginCheck();
  gate.Release();
  gate.Background();
  auto current = gate.BeginCheck();
  assert(stale && current && stale != current);
  assert(!gate.CompleteCheck(stale, true));
  assert(!gate.CompleteCheck(current, false));
  assert(gate.stage() == Gate::Stage::kSkipped);
  assert(!gate.BeginCheck());
  assert(!gate.Park([] { assert(false); }));
  gate.Release();
  for (int i = 0; i < 100; ++i) {
    gate.Background();
    assert(gate.CompleteCheck(gate.BeginCheck(), true));
    std::promise<void> parked;
    auto started = parked.get_future();
    auto worker = std::async(std::launch::async, [&] {
      return gate.Park([&] { parked.set_value(); });
    });
    assert(started.wait_for(1s) == std::future_status::ready);
    gate.Background();
    assert(gate.stage() == Gate::Stage::kParked);
    assert(!gate.Park([] { assert(false); }));
    gate.Release();
    gate.Background();  // May arrive before the old wait actually wakes.
    assert(worker.wait_for(1s) == std::future_status::ready && worker.get());
    assert(gate.stage() == Gate::Stage::kRequested);
    gate.Release();
    gate.Release();
  }
  gate.Background();
  assert(gate.CompleteCheck(gate.BeginCheck(), true));
  assert(gate.Park([&] { gate.Release(); }));  // Wake before wait.
  gate.Background();
  assert(gate.CompleteCheck(gate.BeginCheck(), true));
  std::this_thread::sleep_for(2100ms);
  assert(!gate.Park([] { assert(false); }));
  assert(gate.stage() == Gate::Stage::kSkipped);
}
