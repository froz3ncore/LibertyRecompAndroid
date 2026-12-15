#pragma once

// Full Chinese language pack runtime (extraction-only data).
//
// Text by GTA4 无名汉化组, Xbox 360 revision by 一串猫.
// The runtime uses a locally generated pack and leaves retail files intact.
//
// Wire format from tools/android/pack_zh_full.py (out/zh_full/zh_data.bin),
// all little-endian:
//   header  "ZHFL0006", u32 glyph_count, u32 key_count, u32 eng_count,
//           u32 table_count, u32 blob_size, u32 reserved
//   slots   glyph_count * { u16 px, u16 py, u8 font, u8 ink }
//   ink     glyph_count * CELL*CELL bytes of 8-bit alpha (row major)
//   ascii   3 * 256 bytes: font 0..2 -> character byte -> cell index (0xFF none)
//   tables  table_count * 8-byte NUL-padded ASCII GXT table name
//   keys    key_count * { u16 table_idx, u16 r, u32 hash, u32 off, u32 len }
//           sorted by (table_idx, hash)
//   eng     eng_count * { u32 off, u32 len, u32 key_hash, u16 table_idx, u16 r }
//           sorted by english bytes, then eng_count NUL-terminated english bytes
//   blob    all Chinese byte strings (referenced by off/len)
//
// Two facts drive this header:
//
//  * The double-byte space is sparse. Indices used by the shipped text top out
//    at 3495 while only 3129 are referenced, so `slots_` is indexed by the raw
//    decoded index and its size comes from the pack (glyph_count == 3594, every
//    index 0..3593 has a record except 17, the 0x8091 separator). Never assume
//    a dense 0..N range.
//  * A retail glyph quad samples its WHOLE 128px cell, so Chinese ink placed
//    inside a used cell leaks into the English glyph (the speckles seen around
//    "Marketplace"). The only safe space is the tail blocks the retail font
//    never addresses: 50 blocks in font1, 7 in font2, 45 in font3 at 21px each
//    holding 36 cells. The packer fills them by glyph frequency and records the
//    owning atlas in Slot.font, so the renderer binds font1/2/3 per group.

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <mutex>
#include <optional>
#include <span>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

namespace gta4::zh_full {

inline constexpr unsigned kAtlasExtent = 2048;
inline constexpr unsigned kCell = 21;                  // pixels per baked cell (fits all glyphs in permanent font1+font3)
inline constexpr unsigned kInk = 19;                   // glyph box inside a cell (1px border)
inline constexpr unsigned kGrid = kAtlasExtent / kCell;  // 97 whole cells
inline constexpr unsigned kCellUVScale = kCell;        // UV step = 21/2048
inline constexpr uint32_t kLeadBase = 0x80;
inline constexpr uint32_t kTrailBase = 0x80;
inline constexpr uint8_t kMasterAtlas = 0xFF;          // requested every atlas
inline constexpr unsigned kMaxGlyphs = 8192;           // sanity bound on load
inline constexpr unsigned kSeparatorIndex = 17;        // 0x8091 empty separator
inline constexpr unsigned kFontCount = 3;
inline constexpr uint8_t kNoAsciiCell = 0xFF;

// UV geometry for a baked cell. The 2048-extent atlas is sampled with
// normalized coordinates, so the step is CELL/2048 (NOT 1/GRID: 93*22 = 2046,
// which would drift by a pixel per cell and was the source of the torn glyphs).
struct CellUV {
  float u0, v0, du;
};

inline CellUV CellGeometry(unsigned px, unsigned py) {
  constexpr float unit = 1.0f / float(kAtlasExtent);
  return {float(px) * unit, float(py) * unit, float(kCellUVScale) * unit};
}

struct Header {
  char magic[8];
  uint32_t glyph_count, key_count, eng_count, table_count, blob_size, reserved;
};
static_assert(sizeof(Header) == 32);
// Absolute atlas pixel position, not a grid index: 2048 is not a multiple of
// the tile size, so a global grid would drift against the 128px retail blocks.
struct Slot { uint16_t px, py; uint8_t font, ink; };
static_assert(sizeof(Slot) == 6);
struct alignas(4) KeyRecord {
  uint16_t table_idx, reserved;
  uint32_t hash, off, len;
};
static_assert(sizeof(KeyRecord) == 16);
struct alignas(4) EngRecord {
  uint32_t off, len, key_hash;
  uint16_t table_idx, reserved;
};
static_assert(sizeof(EngRecord) == 16);

struct Entry {
  std::string_view english;   // empty for key-only lookups
  std::string_view chinese;
  uint32_t key_hash = 0;
  uint16_t table_idx = 0;
};

// Immutable process-wide pack. Load() returns nullptr when disabled/absent/
// malformed; never throws.
class Data {
 public:
  static const Data* Load() {
    static const Data* instance = []() -> Data* {
      const char* path = std::getenv("LIBERTY_ZH_FULL");
      if (!path || !*path) return nullptr;
      std::ifstream in(path, std::ios::binary | std::ios::ate);
      if (!in) return nullptr;
      const auto size = in.tellg();
      if (size <= std::streampos(sizeof(Header))) return nullptr;
      std::vector<uint8_t> bytes(static_cast<size_t>(size));
      in.seekg(0);
      if (!in.read(reinterpret_cast<char*>(bytes.data()), bytes.size())) return nullptr;
      auto* data = new (std::nothrow) Data();
      if (!data || !data->Parse(std::move(bytes))) { delete data; return nullptr; }
      return data;
    }();
    return instance;
  }

  // Primary lookup: exact (GXT table name, 32-bit text key).
  std::optional<Entry> LookupKey(std::string_view table, uint32_t hash) const {
    const int16_t ti = TableIndex(table);
    if (ti < 0) return std::nullopt;
    size_t lo = 0, hi = keys_.size();
    while (lo < hi) {
      const auto mid = lo + (hi - lo) / 2;
      const auto& k = keys_[mid];
      if (std::pair<uint16_t, uint32_t>(k.table_idx, k.hash) <
          std::pair<uint16_t, uint32_t>(uint16_t(ti), hash)) lo = mid + 1;
      else hi = mid;
    }
    if (lo < keys_.size() && keys_[lo].table_idx == uint16_t(ti) && keys_[lo].hash == hash)
      return Entry{{}, Blob(keys_[lo].off, keys_[lo].len), hash, uint16_t(ti)};
    return std::nullopt;
  }

  // Fallback lookup: exact whole English string.
  std::optional<Entry> LookupEnglish(std::string_view english) const {
    size_t lo = 0, hi = eng_strings_.size();
    while (lo < hi) {
      const auto mid = lo + (hi - lo) / 2;
      if (eng_strings_[mid] < english) lo = mid + 1;
      else hi = mid;
    }
    if (lo < eng_strings_.size() && eng_strings_[lo] == english) {
      const auto& r = eng_[lo];
      return Entry{english, Blob(r.off, r.len), r.key_hash, r.table_idx};
    }
    return std::nullopt;
  }

  // Template lookup for GXT strings containing ~a~ or ~1~..~9~ placeholders
  // (e.g. autosave overwrite prompts with mission name and date).
  std::optional<Entry> LookupTemplate(std::string_view text, std::string& storage) const {
    // The pause footer joins the weekday, clock and cash at runtime. The
    // three-letter GXT keys have ambiguous short and long translations.
    // Use the full weekday key to get the unambiguous two-glyph label.
    if (text.size() >= 9 && text[0] >= 'A' && text[0] <= 'Z') {
      size_t p = text.find_first_not_of(' ', 3);
      if (p != text.npos && text[p] == '/') {
        p = text.find_first_not_of(' ', p + 1);
        const auto digit = [&](size_t i) { return text[i] >= '0' && text[i] <= '9'; };
        if (p != text.npos && text.size() - p >= 5 && digit(p) && digit(p + 1) &&
            text[p + 2] == ':' && digit(p + 3) && digit(p + 4)) {
          static constexpr std::string_view days[] = {
              "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"};
          static constexpr std::string_view codes[] = {"MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"};
          for (size_t i = 0; i < std::size(days); ++i) {
            if (!text.starts_with(codes[i])) continue;
            if (const auto day = LookupEnglish(days[i])) {
              storage.assign(day->chinese);
              storage.append(text.substr(3));
              return Entry{text, storage, day->key_hash, day->table_idx};
            }
          }
        }
      }
    }
    for (const TemplateEntry& tmpl : templates_) {
      if (tmpl.parts.size() < 2 || tmpl.slots.empty()) continue;
      if (!text.starts_with(tmpl.parts.front()) || !text.ends_with(tmpl.parts.back()))
        continue;
      const size_t min_len = tmpl.literal_bytes + tmpl.slots.size();
      if (text.size() < min_len) continue;
      size_t pos = tmpl.parts.front().size();
      const size_t end_limit = text.size() - tmpl.parts.back().size();
      if (pos > end_limit) continue;
      std::array<std::string_view, 8> captured{};
      bool ok = true;
      for (size_t j = 1; j < tmpl.parts.size(); ++j) {
        const std::string_view lit = tmpl.parts[j];
        size_t next_pos = end_limit;
        if (j + 1 < tmpl.parts.size()) {
          next_pos = text.find(lit, pos);
          if (next_pos == std::string_view::npos || next_pos + lit.size() > end_limit) {
            ok = false;
            break;
          }
        }
        const size_t arg_len = next_pos - pos;
        if (arg_len == 0 || arg_len > 96) {
          ok = false;
          break;
        }
        if (tmpl.slots[j - 1] >= 1) {
          for (size_t k = 0; k < arg_len; ++k) {
            const char c = text[pos + k];
            if (c < '0' || c > '9') { ok = false; break; }
          }
          if (!ok) break;
        }
        captured[j - 1] = text.substr(pos, arg_len);
        pos = next_pos + lit.size();
      }
      if (!ok) continue;
      const auto& r = eng_[tmpl.eng_idx];
      const std::string_view zh = Blob(r.off, r.len);
      if (zh.empty()) continue;
      std::string filled;
      filled.reserve(zh.size() + 64);
      size_t next_a = 0;
      std::array<size_t, 10> next_num{};
      for (size_t p = 0; p < zh.size();) {
        if (zh[p] == '~') {
          const size_t close = zh.find('~', p + 1);
          if (close != std::string_view::npos && close > p + 1) {
            const std::string_view body = zh.substr(p + 1, close - p - 1);
            if (body == "a") {
              size_t match = tmpl.slots.size();
              for (size_t s = next_a; s < tmpl.slots.size(); ++s) {
                if (tmpl.slots[s] == 0) { match = s; break; }
              }
              if (match < tmpl.slots.size()) {
                filled.append(captured[match]);
                next_a = match + 1;
                p = close + 1;
                continue;
              }
            } else if (body.size() == 1 && body[0] >= '1' && body[0] <= '9') {
              const uint8_t slot = uint8_t(body[0] - '0');
              size_t match = tmpl.slots.size();
              for (size_t s = next_num[slot]; s < tmpl.slots.size(); ++s) {
                if (tmpl.slots[s] == slot) { match = s; break; }
              }
              if (match == tmpl.slots.size()) {
                for (size_t s = 0; s < tmpl.slots.size(); ++s) {
                  if (tmpl.slots[s] == slot) { match = s; break; }
                }
              }
              if (match < tmpl.slots.size()) {
                filled.append(captured[match]);
                next_num[slot] = match + 1;
                p = close + 1;
                continue;
              }
            }
          }
          const size_t stop = close == std::string_view::npos ? zh.size() : close + 1;
          filled.append(zh.substr(p, stop - p));
          p = stop;
          continue;
        }
        filled += zh[p];
        ++p;
      }
      storage = std::move(filled);
      return Entry{text, storage, r.key_hash, r.table_idx};
    }
    return std::nullopt;
  }

  std::string_view TableName(uint16_t idx) const {
    return idx < tables_.size() ? tables_[idx] : std::string_view{};
  }
  size_t key_count() const { return keys_.size(); }
  size_t english_count() const { return eng_.size(); }
  size_t table_count() const { return tables_.size(); }
  size_t glyph_count() const { return slots_.size(); }
  unsigned max_index() const { return slots_.empty() ? 0 : unsigned(slots_.size() - 1); }

  // Glyph slot for a decoded index. Sparse space: always bounds-check.
  const Slot* slot(unsigned index) const {
    return index < slots_.size() ? &slots_[index] : nullptr;
  }
  const uint8_t* ink(unsigned index) const {
    const Slot* s = slot(index);
    if (!s || !s->ink) return nullptr;
    return inks_.data() + size_t(index) * kCell * kCell;
  }

  // Retail atlas cell for an ASCII/Latin byte under a given font id. The
  // retail glyphs stay at their native 128px cells; the [MAP] order in
  // fonts.dat is what the guest uses, so this is the same addressing.
  uint8_t ascii_cell(unsigned font, uint8_t byte) const {
    if (font >= kFontCount || ascii_.empty()) return kNoAsciiCell;
    return ascii_[font * 256 + byte];
  }

  std::string_view blob_for_test() const {
    return std::string_view(reinterpret_cast<const char*>(blob_.data()), blob_.size());
  }
  std::string_view key_string(size_t i) const {
    if (i >= keys_.size()) return {};
    return Blob(keys_[i].off, keys_[i].len);
  }
  std::string_view english_string(size_t i) const {
    return i < eng_strings_.size() ? eng_strings_[i] : std::string_view{};
  }

  bool DecodeGlyph(uint8_t lead, uint8_t trail, unsigned& index) const {
    if (lead < kLeadBase || trail < kTrailBase) return false;
    index = ((lead - kLeadBase) << 7) | (trail - kTrailBase);
    return index < slots_.size();
  }

  // Bake the glyphs this atlas owns into it. Each glyph lives in exactly one
  // retail block that has no stock ink, so retail glyphs are never touched.
  // max-merge anyway so nothing existing can be erased. True if any written.
  bool Populate(std::span<uint8_t> alpha, unsigned atlas) const {
    if (atlas >= kFontCount || alpha.size() != size_t(kAtlasExtent) * kAtlasExtent)
      return false;
    bool any = false;
    for (unsigned i = 0; i < slots_.size(); ++i) {
      const Slot& s = slots_[i];
      if (!s.ink || (s.font != atlas && s.font != kMasterAtlas)) continue;
      const uint8_t* pixels = ink(i);
      if (!pixels) continue;
      const unsigned left = s.px;
      const unsigned top = s.py;
      if (left + kCell > kAtlasExtent || top + kCell > kAtlasExtent) return false;
      for (unsigned y = 0; y < kCell; ++y) {
        uint8_t* row = alpha.data() + (top + y) * kAtlasExtent + left;
        const uint8_t* src = pixels + y * kCell;
        for (unsigned x = 0; x < kCell; ++x)
          if (src[x] > row[x]) { row[x] = src[x]; any = true; }
      }
    }
    return any;
  }

 private:
  int16_t TableIndex(std::string_view name) const {
    if (auto p = name.find('\0'); p != std::string_view::npos) name = name.substr(0, p);
    for (size_t i = 0; i < tables_.size(); ++i)
      if (tables_[i] == name) return int16_t(i);
    return -1;
  }
  std::string_view Blob(uint32_t off, uint32_t len) const {
    if (size_t(off) + len > blob_.size()) return {};
    return std::string_view(reinterpret_cast<const char*>(blob_.data()) + off, len);
  }

  bool Parse(std::vector<uint8_t> bytes) {
    storage_ = std::move(bytes);
    if (storage_.size() < sizeof(Header)) return false;
    Header head;
    std::memcpy(&head, storage_.data(), sizeof(head));
    if (std::memcmp(head.magic, "ZHFL0006", 8)) return false;
    if (head.glyph_count < kSeparatorIndex + 1 || head.glyph_count > kMaxGlyphs)
      return false;
    size_t p = sizeof(Header);
    auto need = [&](size_t n) { return p + n <= storage_.size(); };
    const size_t slot_bytes = size_t(head.glyph_count) * sizeof(Slot);
    const size_t ink_bytes = size_t(head.glyph_count) * kCell * kCell;
    if (!need(slot_bytes + ink_bytes + size_t(kFontCount) * 256)) return false;
    slots_.resize(head.glyph_count);
    std::memcpy(slots_.data(), storage_.data() + p, slot_bytes);
    p += slot_bytes;
    inks_.assign(storage_.begin() + long(p), storage_.begin() + long(p + ink_bytes));
    p += ink_bytes;
    ascii_.assign(storage_.begin() + long(p),
                  storage_.begin() + long(p + size_t(kFontCount) * 256));
    p += size_t(kFontCount) * 256;
    tables_.resize(head.table_count);
    for (uint32_t i = 0; i < head.table_count; ++i) {
      if (!need(8)) return false;
      const char* t = reinterpret_cast<const char*>(storage_.data() + p);
      size_t n = 0; while (n < 8 && t[n]) ++n;
      tables_[i] = std::string_view(t, n);
      p += 8;
    }
    keys_.resize(head.key_count);
    if (!need(size_t(head.key_count) * sizeof(KeyRecord))) return false;
    std::memcpy(keys_.data(), storage_.data() + p, size_t(head.key_count) * sizeof(KeyRecord));
    p += size_t(head.key_count) * sizeof(KeyRecord);
    eng_.resize(head.eng_count);
    if (!need(size_t(head.eng_count) * sizeof(EngRecord))) return false;
    std::memcpy(eng_.data(), storage_.data() + p, size_t(head.eng_count) * sizeof(EngRecord));
    p += size_t(head.eng_count) * sizeof(EngRecord);
    eng_strings_.resize(head.eng_count);
    for (uint32_t i = 0; i < head.eng_count; ++i) {
      if (p >= storage_.size()) return false;
      const char* s = reinterpret_cast<const char*>(storage_.data() + p);
      const void* nul = std::memchr(s, 0, storage_.size() - p);
      if (!nul) return false;
      const size_t len = size_t(static_cast<const char*>(nul) - s);
      eng_strings_[i] = std::string_view(s, len);
      p += len + 1;
    }
    if (p > storage_.size()) return false;
    blob_ = std::span<const uint8_t>(storage_.data() + p, storage_.size() - p);
    if (blob_.size() < head.blob_size) return false;
    for (size_t i = 1; i < keys_.size(); ++i)
      if (std::pair(keys_[i-1].table_idx, keys_[i-1].hash) >=
          std::pair(keys_[i].table_idx, keys_[i].hash)) return false;
    for (size_t i = 1; i < eng_strings_.size(); ++i)
      if (!(eng_strings_[i-1] < eng_strings_[i])) return false;
    BuildTemplates();
    return true;
  }

  struct TemplateEntry {
    uint32_t eng_idx = 0;
    uint32_t literal_bytes = 0;
    std::vector<std::string_view> parts;
    std::vector<uint8_t> slots;  // 0 = ~a~, 1..9 = ~1~..~9~
  };

  void BuildTemplates() {
    for (uint32_t i = 0; i < eng_strings_.size(); ++i) {
      const std::string_view s = eng_strings_[i];
      if (s.find('~') == std::string_view::npos) continue;
      TemplateEntry entry;
      entry.eng_idx = i;
      size_t lit_start = 0;
      size_t max_part = 0;
      for (size_t p = 0; p < s.size();) {
        if (s[p] == '~') {
          const size_t close = s.find('~', p + 1);
          if (close != std::string_view::npos && close > p + 1) {
            const std::string_view body = s.substr(p + 1, close - p - 1);
            int slot = -1;
            if (body == "a") slot = 0;
            else if (body.size() == 1 && body[0] >= '1' && body[0] <= '9')
              slot = body[0] - '0';
            if (slot >= 0) {
              if (entry.slots.size() >= 8) {
                entry.slots.clear();
                break;
              }
              const std::string_view part = s.substr(lit_start, p - lit_start);
              entry.parts.push_back(part);
              entry.literal_bytes += uint32_t(part.size());
              max_part = std::max(max_part, part.size());
              entry.slots.push_back(uint8_t(slot));
              lit_start = close + 1;
              p = close + 1;
              continue;
            }
          }
          p = (close == std::string_view::npos) ? s.size() : close + 1;
          continue;
        }
        ++p;
      }
      if (entry.slots.empty()) continue;
      const std::string_view tail = s.substr(lit_start);
      entry.parts.push_back(tail);
      entry.literal_bytes += uint32_t(tail.size());
      max_part = std::max(max_part, tail.size());
      if (entry.literal_bytes >= 10 && max_part >= 4 &&
          (entry.parts.front().size() >= 3 || entry.parts.back().size() >= 3)) {
        templates_.push_back(std::move(entry));
      }
    }
    std::sort(templates_.begin(), templates_.end(),
              [](const TemplateEntry& a, const TemplateEntry& b) {
                return a.literal_bytes > b.literal_bytes;
              });
  }

  std::vector<uint8_t> storage_;
  std::vector<Slot> slots_;
  std::vector<uint8_t> inks_;
  std::vector<uint8_t> ascii_;
  std::vector<std::string_view> tables_;
  std::vector<KeyRecord> keys_;
  std::vector<EngRecord> eng_;
  std::vector<std::string_view> eng_strings_;
  std::vector<TemplateEntry> templates_;
  std::span<const uint8_t> blob_;
};

// ---------------------------------------------------------------------------
// Unified character parser. Measurement, wrapping and drawing MUST iterate
// text with identical rules or double bytes get split. One step consumes:
//   * a '~' command (possibly containing double bytes or PAD_* names): whole
//     token, zero advance (except PAD_* icons), never decoded as glyphs
//   * a Chinese double byte (lead>=0x80, trail>=0x80): one glyph, 2 bytes
//   * an ASCII byte: one retail glyph, 1 byte
// The special pair 0x8091 (index 17) is the translator's empty separator.
// ---------------------------------------------------------------------------
enum class TokenKind : uint8_t { kAscii, kChinese, kCommand, kPadIcon, kSeparator, kEnd };
struct Token {
  TokenKind kind = TokenKind::kEnd;
  uint8_t byte = 0;        // ASCII byte
  unsigned glyph = 0;      // decoded double-byte index (or 0 when unknown)
  uint32_t hash = 0;       // FNV-1a of command body, for icon mapping
  size_t bytes = 0;        // bytes consumed
  bool force_wrap = false; // ~n~
  bool glyph_known = false;  // decoded index has a slot in the pack
};

inline uint32_t CommandHash(std::string_view body) {
  uint32_t h = 2166136261u;
  for (char c : body) h = (h ^ uint8_t(c)) * 16777619u;
  return h;
}

// Advance one token from `pos`. Shared by measure / wrap / draw.
inline Token NextToken(std::string_view text, size_t& pos, const Data* data = nullptr) {
  if (pos >= text.size()) return {};
  const auto ch = uint8_t(text[pos]);
  if (ch == '~') {
    const size_t close = text.find('~', pos + 1);
    if (close == std::string_view::npos) {
      ++pos;  // unterminated command: consume the '~', emit nothing
      Token t; t.kind = TokenKind::kCommand; t.bytes = 1; return t;
    }
    const auto body = text.substr(pos + 1, close - pos - 1);
    const uint32_t h = CommandHash(body);
    Token t;
    t.kind = (body.size() >= 4 && body.substr(0, 4) == "PAD_") ? TokenKind::kPadIcon
                                                               : TokenKind::kCommand;
    t.hash = h;
    t.bytes = close - pos + 1;
    t.force_wrap = (body == "n");
    pos = close + 1;
    return t;
  }
  if (ch >= kLeadBase && pos + 1 < text.size()) {
    const auto trail = uint8_t(text[pos + 1]);
    if (trail >= kTrailBase) {
      unsigned index = 0;
      Token t;
      if (data && data->DecodeGlyph(ch, trail, index)) {
        t.kind = index == kSeparatorIndex ? TokenKind::kSeparator : TokenKind::kChinese;
        t.glyph = index;
        t.glyph_known = true;
      } else if (data) {
        // Sparse space: an index past the pack is not text, draw nothing.
        index = ((ch - kLeadBase) << 7) | (trail - kTrailBase);
        t.kind = index == kSeparatorIndex ? TokenKind::kSeparator : TokenKind::kChinese;
        t.glyph = index;
        t.glyph_known = false;
      } else {
        index = ((ch - kLeadBase) << 7) | (trail - kTrailBase);
        t.kind = index == kSeparatorIndex ? TokenKind::kSeparator : TokenKind::kChinese;
        t.glyph = index;
        t.glyph_known = true;
      }
      t.bytes = 2;
      pos += 2;
      return t;
    }
  }
  Token t;
  t.kind = TokenKind::kAscii;
  t.byte = ch;
  t.bytes = 1;
  ++pos;
  return t;
}

enum class AlignMode : uint8_t { kCenter = 0, kLeft = 1, kRight = 2 };

// A replacement run driving the native font renderer.
struct Run {
  std::string_view text;
  float width = 0;           // retail advance of the visible English source
  float retail_y = 0;        // retail f2 (line y anchor passed to sub_821F1EE0)
  bool drawn = false;
  unsigned drawn_glyphs = 0;
  AlignMode align = AlignMode::kCenter;
  uint32_t guest_source = 0; // PPU address of the English source record
  uint32_t guest_source_len = 0;
  bool subtitle = false;
  bool direct_dlc = false;
};

// Localized DLC text uses the same font records as the base Chinese pack.
// Accept only complete pairs with available ink so English and unsupported
// encodings stay on the retail path.
inline bool IsDlcChinese(std::string_view text, const Data& data) {
  bool chinese = false;
  for (size_t p = 0; p < text.size();) {
    const Token token = NextToken(text, p, &data);
    if (token.kind == TokenKind::kEnd || !token.bytes) return false;
    if (token.kind == TokenKind::kAscii && token.byte >= kLeadBase) return false;
    if (token.kind == TokenKind::kChinese) {
      if (!data.ink(token.glyph)) return false;
      chinese = true;
    }
  }
  return chinese;
}

inline bool ContainsTokenSpan(std::string_view text, std::string_view span) {
  for (size_t p = 0; p < text.size();) {
    if (text.substr(p).starts_with(span)) {
      const size_t end = p + span.size();
      while (p < end) {
        const Token token = NextToken(text, p);
        if (!token.bytes) return false;
      }
      return p == end;
    }
    const Token token = NextToken(text, p);
    if (!token.bytes) return false;
  }
  return false;
}

// Retail prefixes spoken dialogue with ~z~ before it splits the lines.
inline bool IsSubtitleText(std::string_view submitted) {
  const size_t first = submitted.find_first_not_of(' ');
  return first != std::string_view::npos && submitted.substr(first).starts_with("~z~");
}

inline float SubtitleLineLeft(float width) {
  return (1.0f - width) * 0.5f;
}

// Expanding a line's fitting budget must never move its retail anchor.
// In particular, short centered HUD messages do not start at the left
// edge of the wider subtitle area.
inline float AnchoredLineLeft(AlignMode align, float x, float retail_width,
                              float drawn_width) {
  if (align == AlignMode::kLeft || !(retail_width > 0.0f)) return x;
  const float delta = retail_width - drawn_width;
  return x + (align == AlignMode::kRight ? delta : delta * 0.5f);
}

inline thread_local Run* drawing = nullptr;
inline thread_local uint32_t batch_start = 0;

// sub_821F6E38 receives the full GXT sentence before the engine word-wraps it
// into line fragments; the batch layer then only ever sees the fragments
// (e.g. "The circle around the radar"), so whole-string lookup fails for any
// wrapped text (help box / tutorial hint / long subtitles). Remembering the
// full submitted strings and their retail justification lets both wrapped
// fragments and single-line menus align to their exact retail anchor.
namespace detail {
struct RecentItem {
  std::string text;
  uint8_t justify = 0;
};
struct RecentTexts {
  std::mutex mutex;
  std::array<RecentItem, 48> items;
  size_t next = 0;
  size_t count = 0;
};
inline RecentTexts& RecentStorage() {
  static RecentTexts storage;
  return storage;
}
}  // namespace detail

inline void RememberSubmitted(std::string_view text, uint8_t justify = 0) {
  if (text.empty() || text.size() > 2048) return;
  auto& s = detail::RecentStorage();
  std::lock_guard<std::mutex> lock(s.mutex);
  for (size_t i = 0; i < s.count; ++i) {
    if (s.items[i].text == text) {
      s.items[i].justify = justify;
      return;
    }
  }
  s.items[s.next].text.assign(text.data(), text.size());
  s.items[s.next].justify = justify;
  s.next = (s.next + 1) % s.items.size();
  if (s.count < s.items.size()) ++s.count;
}

inline std::vector<std::string> RecentSubmitted() {
  auto& s = detail::RecentStorage();
  std::lock_guard<std::mutex> lock(s.mutex);
  std::vector<std::string> out;
  out.reserve(s.count);
  const size_t cap = s.items.size();
  for (size_t i = 0; i < s.count; ++i) {
    const size_t idx = (s.next + cap - 1 - i) % cap;
    out.push_back(s.items[idx].text);
  }
  return out;
}

inline bool LookupSubmittedJustify(std::string_view text, uint8_t& out_justify) {
  if (text.empty()) return false;
  auto& s = detail::RecentStorage();
  std::lock_guard<std::mutex> lock(s.mutex);
  const size_t cap = s.items.size();
  for (size_t i = 0; i < s.count; ++i) {
    const size_t idx = (s.next + cap - 1 - i) % cap;
    std::string_view candidate = s.items[idx].text;
    while (!candidate.empty() && candidate.front() == ' ') candidate.remove_prefix(1);
    while (!candidate.empty() && candidate.back() == ' ') candidate.remove_suffix(1);
    if (candidate == text) {
      out_justify = s.items[idx].justify;
      return true;
    }
  }
  return false;
}

// Number of visible units in an English range: one per visible ASCII byte,
// zero for '~' commands. Used to align a wrapped line with the Chinese.
inline size_t VisibleUnits(std::string_view s, size_t from, size_t to,
                           const Data* data = nullptr) {
  size_t units = 0, p = from;
  while (p < to) {
    const Token t = NextToken(s, p, data);
    if (t.kind == TokenKind::kEnd || !t.bytes || p > to) break;
    // Spaces are zero-width in the alignment maths: excluding them makes the
    // end boundary of one wrapped line identical to the start boundary of the
    // next (the line break sits on the space), so slices tile the Chinese
    // without dropping or repeating a character.
    if (t.kind == TokenKind::kAscii && t.byte > 32) ++units;
    else if (t.kind == TokenKind::kPadIcon) ++units;
  }
  return units;
}

inline std::vector<std::string_view> SplitForceWrapSegments(std::string_view text,
                                                        const Data* data = nullptr) {
  std::vector<std::string_view> segs;
  size_t seg_start = 0;
  for (size_t p = 0; p < text.size();) {
    const size_t before = p;
    const Token t = NextToken(text, p, data);
    if (t.kind == TokenKind::kEnd || !t.bytes) break;
    if (t.force_wrap) {
      segs.push_back(text.substr(seg_start, before - seg_start));
      seg_start = p;
    }
  }
  segs.push_back(text.substr(seg_start));
  return segs;
}

// Chinese slice corresponding to an English visible range [begin, end) inside
// `full_english`. Cuts only on token boundaries so a double byte is never
// split, and keeps '~' commands attached to the surrounding text.
inline std::string SliceChinese(std::string_view full_english,
                                std::string_view chinese,
                                size_t begin, size_t end, const Data& data) {
  const auto en_segs = SplitForceWrapSegments(full_english, &data);
  if (en_segs.size() > 1) {
    const auto zh_segs = SplitForceWrapSegments(chinese, &data);
    if (en_segs.size() == zh_segs.size()) {
      for (size_t i = 0; i < en_segs.size(); ++i) {
        const size_t seg_off = size_t(en_segs[i].data() - full_english.data());
        const size_t seg_end = seg_off + en_segs[i].size();
        if (begin >= seg_off && end <= seg_end) {
          const size_t seg_vis = VisibleUnits(en_segs[i], 0, en_segs[i].size(), &data);
          const size_t sub_vis =
              VisibleUnits(en_segs[i], begin - seg_off, end - seg_off, &data);
          if (seg_vis > 0 && sub_vis == seg_vis) return std::string(zh_segs[i]);
          return SliceChinese(en_segs[i], zh_segs[i], begin - seg_off, end - seg_off, data);
        }
      }
    }
  }
  const size_t total = VisibleUnits(full_english, 0, full_english.size(), &data);
  if (!total) return {};
  const size_t before =
      VisibleUnits(full_english, 0, std::min(begin, full_english.size()), &data);
  const size_t frag = VisibleUnits(full_english, std::min(begin, full_english.size()),
                                   std::min(end, full_english.size()), &data);
  // Token list of the Chinese string (visible tokens only).
  struct Span {
    size_t offset;
    size_t bytes;
    bool forbidden_start;
  };
  auto is_forbidden_start = [](const Token& t) -> bool {
    if (t.kind == TokenKind::kChinese) {
      switch (t.glyph) {
        case 18:    // 、
        case 19:    // 。
        case 22:    // 》
        case 24:    // 」 / ’
        case 26:    // 』 / ”
        case 3459:  // ！
        case 3460:  // ，
        case 3462:  // ：
        case 3463:  // ；
        case 3464:  // ？
          return true;
        default:
          return false;
      }
    }
    if (t.kind == TokenKind::kAscii) {
      switch (t.byte) {
        case '.':
        case ',':
        case '!':
        case '?':
        case ':':
        case ';':
        case ')':
        case ']':
          return true;
        default:
          return false;
      }
    }
    return false;
  };
  std::vector<Span> spans;
  for (size_t p = 0; p < chinese.size();) {
    const Token t = NextToken(chinese, p, &data);
    if (t.kind == TokenKind::kEnd || !t.bytes) break;
    if (t.kind != TokenKind::kCommand)
      spans.push_back({p - t.bytes, t.bytes, is_forbidden_start(t)});
  }
  if (spans.empty()) return {};
  const size_t units = spans.size();
  auto boundary = [&](size_t visible) -> size_t {
    const double f = double(visible) / double(total);
    size_t u = static_cast<size_t>(std::llround(f * double(units)));
    u = std::min(u, units);
    // Kinsoku shori: avoid starting a wrapped continuation on closing or
    // separating punctuation; attach it to the end of the preceding line, or
    // pull one preceding glyph down if only trailing punctuation remains.
    if (u > 0 && u < units && spans[u].forbidden_start) {
      size_t next = u;
      while (next < units && spans[next].forbidden_start) ++next;
      if (next < units) u = next;
      else if (u >= 2 && !spans[u - 1].forbidden_start) --u;
    }
    return u;
  };
  const size_t u0 = boundary(before);
  const size_t u1 = std::max(u0, boundary(before + frag));
  if (u1 <= u0) return {};
  const size_t start = spans[u0].offset;
  const size_t stop = spans[u1 - 1].offset + spans[u1 - 1].bytes;
  return std::string(chinese.substr(start, stop - start));
}

}  // namespace gta4::zh_full
