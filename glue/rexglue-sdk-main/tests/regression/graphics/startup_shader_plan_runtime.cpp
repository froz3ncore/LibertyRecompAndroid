#include "../../../src/graphics/gta4_native/startup_shader_plan.h"
#include <cassert>
#include <iostream>

int main() {
  using Plan = rex::graphics::gta4_native::StartupShaderPlan;
  Plan p;
  assert(p.Select(128).empty());
  p.Add(0, 4);
  p.Add(3, 0);
  p.Add(1, 7);
  p.Add(2, 7);
  p.Add(2, 7);
  assert(p.Select(0).empty());
  assert((p.Select(1) == std::vector<Plan::Stage>{{false, 3}}));
  assert((p.Select(2) == std::vector<Plan::Stage>{{false, 2}, {true, 7}}));
  assert((p.Select(4) == std::vector<Plan::Stage>{{false, 2}, {true, 7}, {false, 1}, {false, 3}}));
  for (int i = 1; i <= 4096; ++i) p.Add(i, i);
  assert(p.Select(128).size() == 128);
  std::cout << "PASS startup shader pairing, priority, deduplication and limits\n";
}
