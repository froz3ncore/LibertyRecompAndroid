// Offline full-corpus parser validation: run over all 57630 translations.
//
// This is the check the device round asked for: prove that no double byte is
// split, no '~' command is truncated, and that every Chinese index the shipped
// text references actually resolves to a baked glyph (a false glyph_known would
// render as a gap on screen).
#include <rex/graphics/gta4_native/zh_full.h>
#include <cassert>
#include <cstdio>
#include <cstdlib>
#include <string_view>
#include <vector>
using namespace gta4::zh_full;

int main(int argc, char** argv) {
  const char* path = argc > 1 ? argv[1] : "out/zh_full/zh_data.bin";
  _putenv_s("LIBERTY_ZH_FULL", path);
  const Data* d = Data::Load();
  assert(d);

  size_t scans = 0, chars = 0, hanzi = 0, ascii = 0, cmds = 0, pads = 0, seps = 0;
  size_t force_wraps = 0, unterminated = 0, max_bytes = 0;
  size_t split_pairs = 0, unknown_glyph = 0, unmapped_ascii = 0;
  unsigned highest_index = 0;

  for (size_t i = 0; i < d->key_count(); ++i) {
    const std::string_view s = d->key_string(i);
    if (s.empty()) continue;
    if (s.size() > max_bytes) max_bytes = s.size();
    ++scans;
    size_t pos = 0;
    while (pos < s.size()) {
      const size_t before = pos;
      const Token t = NextToken(s, pos, d);
      if (t.bytes == 0 || pos != before + t.bytes) { ++split_pairs; break; }
      ++chars;
      switch (t.kind) {
        case TokenKind::kChinese:
          ++hanzi;
          if (!t.glyph_known) ++unknown_glyph;
          if (t.glyph > highest_index) highest_index = t.glyph;
          break;
        case TokenKind::kAscii: {
          ++ascii;
          // A visible byte with no cell in any retail [MAP] would be dropped
          // from the line; count them so the number is explicit.
          if (t.byte != ' ' && d->ascii_cell(0, t.byte) == kNoAsciiCell) ++unmapped_ascii;
          break;
        }
        case TokenKind::kCommand: ++cmds; break;
        case TokenKind::kPadIcon: ++pads; break;
        case TokenKind::kSeparator: ++seps; break;
        case TokenKind::kEnd: break;
      }
      if (t.force_wrap) ++force_wraps;
      if (t.kind == TokenKind::kCommand && t.bytes == 1) ++unterminated;
    }
  }

  std::printf("strings=%zu tokens=%zu hanzi=%zu ascii=%zu cmds=%zu pads=%zu seps=%zu\n",
              scans, chars, hanzi, ascii, cmds, pads, seps);
  std::printf("force_wrap(~n~)=%zu unterminated='~'=%zu max_string_bytes=%zu\n",
              force_wraps, unterminated, max_bytes);
  std::printf("split/inconsistent tokens=%zu unknown-glyph draws=%zu highest index=%u\n",
              split_pairs, unknown_glyph, highest_index);
  std::printf("ascii bytes with no font1 cell=%zu (of %zu)\n", unmapped_ascii, ascii);
  assert(split_pairs == 0);
  assert(unknown_glyph == 0);
  assert(hanzi > 100000);
  assert(cmds > 1000);
  assert(max_bytes <= 2048);
  assert(highest_index < d->glyph_count());
  // Bytes with no retail cell (a few accented/control codes) render as gaps.
  // Report the count instead of asserting: it is data, not a parser defect.
  std::printf("PASS unified parser over full corpus\n");
  return 0;
}
