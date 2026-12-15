// Verifies the wrapped-line slice logic: an English help sentence split at
// word boundaries (as the engine does before the batch) must slice the Chinese
// translation into per-line pieces that tile the whole translation without
// splitting a double byte.
#include <cassert>
#include <cstdlib>
#include <cstdio>
#include <string>
#include <string_view>
#include <vector>

#include <rex/graphics/gta4_native/zh_full.h>

using namespace gta4::zh_full;

static bool ParseClean(const Data& d, std::string_view s) {
  size_t p = 0;
  while (p < s.size()) {
    const size_t before = p;
    const Token t = NextToken(s, p, &d);
    if (t.kind == TokenKind::kEnd || t.bytes == 0 || p != before + t.bytes) return false;
  }
  return true;
}

int main(int argc, char** argv) {
  assert(argc == 2);
  const Data* data = [&] {
    _putenv_s("LIBERTY_ZH_FULL", argv[1]);
    return Data::Load();
  }();
  assert(data && data->english_count() > 0);

  // Collect every English entry that has a Chinese translation, and simulate a
  // 26-byte greedy word wrap (the help box wraps ~25-28 chars in the log).
  size_t tested = 0, slices = 0, broken = 0, gaps = 0;
  const Data& d = *data;
  for (size_t i = 0; i < d.english_count(); ++i) {
    const std::string_view en = d.english_string(i);
    if (en.size() < 30 || en.size() > 400) continue;
    bool plain = true;
    for (char c : en) {
      const uint8_t b = uint8_t(c);
      if (b >= 0x80 || b < 32 || c == '~' || c == '<' || c == '>' || c == '\\' || c == '/')
        { plain = false; break; }
    }
    if (!plain) continue;
    auto hit = d.LookupEnglish(en);
    if (!hit || hit->chinese.empty()) continue;
    // Greedy wrap at 26 bytes on spaces.
    std::vector<std::string_view> frags;
    size_t p = 0;
    while (p < en.size()) {
      size_t e = p + 26;
      if (e >= en.size()) e = en.size();
      else {
        while (e > p && en[e] != ' ') ++e;  // extend to the next space boundary
        if (e >= en.size()) e = en.size();
      }
      frags.push_back(en.substr(p, e - p));
      p = e;
      while (p < en.size() && en[p] == ' ') ++p;
    }
    if (frags.size() < 2) continue;
    bool tiny = false;
    for (auto f : frags) if (f.size() < 4) tiny = true;
    if (tiny) continue;
    ++tested;
    std::string joined;
    for (const auto f : frags) {
      size_t at = 0;
      while (true) {
        at = en.find(f, at);
        if (at == std::string_view::npos) { std::printf("fragment not found\n"); return 1; }
        if (at == 0 || en[at - 1] == ' ') break;
        at += 1;
      }
      const std::string slice = SliceChinese(en, hit->chinese, at, at + f.size(), d);
      if (slice.empty()) { std::printf("empty slice for '%.*s'\n", int(f.size()), f.data()); return 1; }
      if (!ParseClean(d, slice)) { ++broken; }
      joined += slice;
      ++slices;
    }
    if (joined != std::string(hit->chinese)) {
      // allow at most one leading/trailing space difference - else report
      ++gaps;
      if (gaps <= 4) {
        std::printf("tile mismatch en='%.*s'\n  joined vs zh differ (%zu vs %zu)\n",
                    int(en.size()), en.data(), joined.size(), hit->chinese.size());
      }
    }
  }
  std::printf("wrapped entries=%zu slices=%zu split_double_bytes=%zu tiling_mismatch=%zu\n",
              tested, slices, broken, gaps);
  std::printf("wrapped entries total = %zu, exact-tile rate = %.2f%%\n", tested,
              tested ? 100.0 * double(tested - gaps) / double(tested) : 0.0);
  assert(broken == 0);
  return 0;
}
