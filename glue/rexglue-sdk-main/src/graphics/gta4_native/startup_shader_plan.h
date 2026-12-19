#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <map>
#include <set>
#include <utility>
#include <vector>

namespace rex::graphics::gta4_native {

// Prioritize complete vertex/pixel pairs used by multiple learned pipelines.
// Never use guest handles or shader binaries from the recipe file.
class StartupShaderPlan {
 public:
  using Pair = std::pair<uint64_t, uint64_t>;
  using Stage = std::pair<bool, uint64_t>;  // pixel, stock hash
  void Add(uint64_t vertex, uint64_t pixel) {
    if (vertex) ++counts_[{vertex, pixel}];
  }

  std::vector<Stage> Select(size_t limit) const {
    std::vector<std::pair<Pair, size_t>> ranked(counts_.begin(), counts_.end());
    std::stable_sort(ranked.begin(), ranked.end(),
                     [](const auto& a, const auto& b) { return a.second > b.second; });
    std::set<Stage> seen;
    std::vector<Stage> result;
    for (const auto& [pair, count] : ranked) {
      const Stage vs{false, pair.first}, ps{true, pair.second};
      const size_t needed = !seen.contains(vs) + (pair.second && !seen.contains(ps));
      if (needed > limit - result.size()) continue;
      if (seen.insert(vs).second) result.push_back(vs);
      if (pair.second && seen.insert(ps).second) result.push_back(ps);
      if (result.size() == limit) break;
    }
    return result;
  }

 private:
  std::map<Pair, size_t> counts_;
};

}  // namespace rex::graphics::gta4_native
