#include "gta4_font_selection_trace.h"
#include "gta4_font_selection_policy.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <limits>
#include <mutex>
#include <string>
#include <unordered_set>
#include <vector>

#include <nlohmann/json.hpp>
#include <xxhash.h>
#include <rex/cvar.h>
#include <rex/diagnostics/policy.h>
#include <rex/filesystem.h>
#include <rex/graphics/gta4_native/zh_menu.h>
#include <rex/graphics/gta4_native/zh_full.h>
#include <rex/logging.h>
#include <rex/runtime.h>
#include "gta4_init.h"
#ifdef __ANDROID__
#include <android/log.h>
#endif

REXCVAR_DEFINE_BOOL(gta4_trace_font_selection, false, "GTA IV/Diagnostics",
                    "Bounded text-role, actual glyph-cell, and font texture binding observations")
    .lifecycle(rex::cvar::Lifecycle::kRequiresRestart);

namespace {
namespace policy = gta4::font_selection;
constexpr uint32_t kStateIndex = 0x82A935A4;
constexpr uint32_t kStates = 0x82B9A118;
constexpr uint32_t kGlyphState = 0x82A94478;
constexpr uint32_t kLookup = 0x82B990C0;
constexpr uint32_t kDescriptors = 0x82B999C0;
constexpr uint32_t kEpisode = 0x82B39504;
std::atomic<uint64_t> next_event{1};
thread_local uint64_t active_glyph = 0;

bool Enabled() {
  return REXCVAR_GET(gta4_trace_font_selection) &&
         rex::diagnostics::IsEnabled(rex::diagnostics::Category::kLogging);
}
bool Readable(uint8_t* base, uint32_t address, size_t bytes) {
  if (!base || !address || !bytes || uint64_t(address) + bytes > uint64_t(UINT32_MAX) + 1)
    return false;
  auto* kernel = REX_KERNEL_STATE();
  auto* memory = kernel ? kernel->memory() : nullptr;
  auto* heap = memory ? memory->LookupHeap(address) : nullptr;
  const uint32_t last = uint32_t(uint64_t(address) + bytes - 1);
  if (!heap || heap != memory->LookupHeap(last))
    return false;
  const auto access = heap->QueryRangeAccess(address, last);
  using rex::memory::PageAccess;
  return access == PageAccess::kReadOnly || access == PageAccess::kReadWrite ||
         access == PageAccess::kExecuteReadOnly || access == PageAccess::kExecuteReadWrite;
}
uint32_t Read32(uint8_t* base, uint32_t address) {
  uint32_t value = 0;
  std::memcpy(&value, rex::memory::GuestPtr(base, address), sizeof(value));
  return __builtin_bswap32(value);
}
uint8_t Read8(uint8_t* base, uint32_t address) {
  return *rex::memory::GuestPtr(base, address);
}
[[maybe_unused]] void Write8(uint8_t* base, uint32_t address, uint8_t value) {
  *rex::memory::GuestPtr(base, address) = value;
}
uint32_t Episode(uint8_t* base) {
  return Readable(base, kEpisode, 4) ? Read32(base, kEpisode) : UINT32_MAX;
}
uint32_t Owner(uint8_t* base, uint32_t font) {
  if (font > 2)
    return 0;
  const uint32_t address = kDescriptors + font * 500 + 476;
  return Readable(base, address, 4) ? Read32(base, address) : 0;
}
uint32_t Frame(uint8_t* base) {
  constexpr uint32_t device_slot = 0x831C22A4;
  if (!Readable(base, device_slot, 4))
    return 0;
  const uint32_t device = Read32(base, device_slot);
  if (device > UINT32_MAX - 16544 || !Readable(base, device + 16544, 4))
    return 0;
  return Read32(base, device + 16544);
}
struct Budget {
  std::mutex mutex;
  std::unordered_set<std::string> seen;
  bool exhausted = false;
  bool Take(std::string key, size_t limit, const char* point) {
    std::lock_guard lock(mutex);
    if (seen.contains(key))
      return false;
    if (seen.size() >= limit) {
      if (!exhausted) {
        exhausted = true;
        REXLOG_INFO("gta4-font-selection: point=limit kind={} limit={} coverage=partial", point,
                    limit);
      }
      return false;
    }
    seen.insert(std::move(key));
    return true;
  }
};
Budget texts, glyphs, bindings, selections;
struct FontState {
  uint32_t address = 0, channel = UINT32_MAX, font = UINT32_MAX, bank = UINT32_MAX;
  bool valid = false;
};
FontState SubmissionState(const PPCContext& ctx, uint8_t* base) {
  FontState state;
  if (!Readable(base, kStateIndex, 4))
    return state;
  state.channel = Read32(base, kStateIndex);
  if (state.channel == UINT32_MAX) {
    if (!Readable(base, ctx.r13.u32, 4))
      return state;
    const uint32_t tls = Read32(base, ctx.r13.u32);
    if (tls > UINT32_MAX - 8 || !Readable(base, tls + 8, 4))
      return state;
    state.channel = (Read32(base, tls + 8) >> 2) & 1;
  }
  if (state.channel > 1)
    return state;
  state.address = kStates + state.channel * 68;
  if (!Readable(base, state.address, 68))
    return state;
  state.font = Read8(base, state.address + 40);
  state.bank = Read8(base, state.address + 41);
  state.valid = state.font <= 2 && state.bank <= 2;
  return state;
}
struct Face {
  uint32_t first = 0, last = 0;
  std::string filename, sha;
  std::unordered_set<uint32_t> fallback;
};
struct Atlas {
  bool valid = false;
  std::string file;
  uint64_t png_hash = 0;
  std::vector<Face> faces;
};
const Atlas& Manifest(std::string_view profile, uint32_t logical) {
  static const auto all = [] {
    std::array<std::array<Atlas, 3>, 3> result{};
    const auto root =
        rex::filesystem::GetResourcesFolder() / "font_atlases";
    const std::array<std::string, 3> profiles = {"gta4", "tlad", "tbogt"};
    for (size_t p = 0; p < profiles.size(); ++p) {
      const auto folder = p ? root / profiles[p] : root;
      try {
        std::ifstream stream(folder / "manifest.json");
        const auto doc = nlohmann::json::parse(stream);
        for (size_t index = 0; index < 3; ++index) {
          auto& item = result[p][index];
          const auto name = "font" + std::to_string(index + 1);
          const auto& definition = doc.at("atlases").at(name);
          item.file = (folder / definition.at("file").get<std::string>()).string();
          std::ifstream png(item.file, std::ios::binary);
          std::vector<char> bytes{std::istreambuf_iterator<char>(png),
                                  std::istreambuf_iterator<char>()};
          if (bytes.empty())
            continue;
          item.png_hash = XXH3_64bits(bytes.data(), bytes.size());
          for (const auto& value : definition.at("vector_ranges")) {
            Face face;
            face.first = value.at("first_cell").get<uint32_t>();
            face.last = value.at("last_cell_exclusive").get<uint32_t>();
            face.filename = value.at("font").get<std::string>();
            face.sha = value.value("font_sha256", "not-recorded");
            for (auto cell : value.at("preserved_edge_cells"))
              face.fallback.insert(cell.get<uint32_t>());
            item.faces.push_back(std::move(face));
          }
          item.valid = true;
          REXLOG_INFO(
              "gta4-font-selection: point=atlas-manifest profile={} atlas={} path={} "
              "png-hash={:016X} alpha-source=renderer-atlas-load-log",
              profiles[p], name, item.file, item.png_hash);
        }
      } catch (const std::exception& error) {
        REXLOG_WARN("gta4-font-selection: point=manifest-unavailable profile={} reason={}",
                    profiles[p], error.what());
      }
    }
    return result;
  }();
  static const Atlas missing;
  if (logical < 1 || logical > 3)
    return missing;
  const size_t p = profile == "tlad" ? 1 : profile == "tbogt" ? 2 : 0;
  return all[p][logical - 1];
}
struct GlyphScope {
  uint64_t previous;
  explicit GlyphScope(uint64_t id) : previous(active_glyph) { active_glyph = id; }
  ~GlyphScope() { active_glyph = previous; }
};
}  // namespace

void GTA4_FontSelectionTraceText(const PPCContext& ctx, uint8_t* base) {
  if (!Enabled())
    return;
  const auto state = SubmissionState(ctx, base);
  const uint32_t address = ctx.r5.u32;
  if (!state.valid || !Readable(base, address, 256))
    return;
  std::string raw, preview;
  bool terminated = false;
  for (uint32_t i = 0; i < 256; ++i) {
    const uint8_t c = Read8(base, address + i);
    if (!c) {
      terminated = true;
      break;
    }
    raw.push_back(char(c));
    if (i >= 96)
      continue;
    if (c == '"' || c == '\\')
      preview.push_back('\\');
    if (c >= 32 && c < 127)
      preview.push_back(char(c));
    else
      preview += fmt::format("\\x{:02X}", c);
  }
  if (raw.empty())
    return;
  const uint64_t hash = XXH3_64bits(raw.data(), raw.size());
  const uint32_t caller = ctx.lr;
  if (!texts.Take(fmt::format("{:08X}:{}:{}:{:016X}", caller, state.font, state.bank, hash), 384,
                  "text-submit"))
    return;
  REXLOG_INFO(
      "gta4-font-selection: point=text-submit event={} frame={} kind={} caller={:08X} "
      "channel={} state={:08X} font-id={} atlas=font{} bank={} owner={:08X} "
      "episode={} prefix-hash={:016X} prefix-bytes={} terminated={} text=\"{}\" "
      "evidence=actual-submission-state inline-font-changes-possible=true gpu-verified=false",
      next_event.fetch_add(1), Frame(base), policy::Kind(caller), caller, state.channel,
      state.address, state.font, policy::LogicalAtlas(state.font), policy::Bank(state.bank),
      Owner(base, state.font), Episode(base), hash, raw.size(), terminated, preview);
}

extern "C" void sub_821F2ED0(PPCContext& ctx, uint8_t* base) {
  if (!Enabled()) {
    __imp__sub_821F2ED0(ctx, base);
    return;
  }
  const int32_t requested = ctx.r3.s32;
  const uint32_t caller = ctx.lr;
  __imp__sub_821F2ED0(ctx, base);
  const auto state = SubmissionState(ctx, base);
  if (!state.valid ||
      !selections.Take(fmt::format("{:08X}:{}:{}:{}", caller, requested, state.font, state.bank),
                       128, "style-select"))
    return;
  const auto expected = policy::DecodeStyle(requested);
  REXLOG_INFO(
      "gta4-font-selection: point=style-select caller={:08X} requested={} font-id={} "
      "atlas=font{} bank={} policy-match={} evidence=post-retail-setter",
      caller, requested, state.font, policy::LogicalAtlas(state.font), policy::Bank(state.bank),
      state.font == expected.font && state.bank == expected.bank);
}

// This one caller explicitly spills r28 (cursor) and r25 (exclusive end).
// Keep the stock line measurement, anchor, font binding, colour and effects.
static bool DrawMenuLabel(PPCContext& ctx, uint8_t* base) {
  using namespace gta4::zh_menu;
  const auto start = batch_start, pos = ctx.r28.u32, end = ctx.r25.u32;
  if (ctx.lr != 0x821F5978 || pos < start || pos >= end || end - start > 512 ||
      Read32(base, kGlyphState + 44)) return false;
  const auto* bytes = reinterpret_cast<const char*>(rex::memory::GuestPtr(base, start));
  const Label label = Match({bytes, end - start}, pos - start);
  if (!label.count || Episode(base) != 0 ||
      !REXCVAR_QUERY(bool, gta4_native_vector_fonts)) return false;
  Run run{label, 0};
  PPCContext measure = ctx;
  for (char c : label.text) {
    measure.r3.u64 = c - 32;
    measure.r4.u64 = 1;
    __imp__sub_821F1588(measure, base);
    run.width += float(measure.f1.f64);
  }
  if (!(run.width > 0 && run.width <= 1)) return false;
  auto* previous = drawing;
  drawing = &run;
  __imp__sub_821F1EE0(ctx, base);
  drawing = previous;
  // The caller performs the final increment. Never skip the English text
  // when the renderer declined the replacement or the first glyph was culled.
  if (run.drawn) ctx.r28.u64 = pos + label.text.size() - 1;
  return true;
}

static std::optional<gta4::zh_full::Entry> LookupEnglishOrTemplate(
    const gta4::zh_full::Data& data, std::string_view source, std::string& storage) {
  if (auto hit = data.LookupEnglish(source)) return hit;
  return data.LookupTemplate(source, storage);
}

// Full Chinese pack: whole-string replacement at the draw-batch layer. The
// batch carries the GXT string verbatim (including '~' commands), so an exact
// English match is unambiguous for 29676 strings. The pack also stores the
// exact (table,key) map for a future lookup-layer hook; when only the rendered
// string is available this fallback is used. Chinese bytes never overwrite
// guest memory: the replacement run is drawn by sub_821F1670 instead.
static bool DrawFullLabel(PPCContext& ctx, uint8_t* base) {
  using namespace gta4::zh_full;
  const auto* data = Data::Load();
  if (!data) return false;
  const auto start = batch_start, pos = ctx.r28.u32, end = ctx.r25.u32;
  if (ctx.lr != 0x821F5978 || pos < start || pos >= end || end - start > 4096 ||
      Read32(base, kGlyphState + 44)) return false;
  const auto* bytes = reinterpret_cast<const char*>(rex::memory::GuestPtr(base, start));
  const std::string_view batch(bytes, end - start);
  const size_t cursor = pos - start;
  // Find the NUL-terminated record containing `cursor`. Retail sub_821F5788
  // consumes leading '~...~' commands (such as '~z~' on 24k+ subtitles, '~s~',
  // '~r~', or leading icon commands) before calling sub_821F1EE0 on the first
  // printable byte, so walk any leading '~...~' tags from `rec` to verify
  // `cursor` is at the logical start of the record rather than mid-sentence.
  size_t rec = 48;
  size_t source_start = 0;
  size_t source_end = 0;
  std::string_view source;
  std::vector<std::string_view> leading_icons;
  while (rec <= cursor && rec < batch.size()) {
    size_t e = batch.find('\0', rec);
    if (e == std::string_view::npos) e = batch.size();
    if (cursor >= e) {
      rec = ((e + 4) & ~size_t(3)) + 48;
      continue;
    }
    size_t p = rec;
    while (p < cursor && batch[p] == '~') {
      const size_t close = batch.find('~', p + 1);
      if (close == std::string_view::npos || close + 1 > cursor) break;
      const std::string_view tok = batch.substr(p, close + 1 - p);
      if (GTA4_ZhFullLookupIconToken(ctx, base, tok) != 0)
        leading_icons.push_back(tok);
      p = close + 1;
    }
    if (p == cursor) {
      auto text = batch.substr(rec, e - rec);
      while (!text.empty() && text.front() == ' ') text.remove_prefix(1);
      while (!text.empty() && text.back() == ' ') text.remove_suffix(1);
      const size_t t_start = size_t(text.data() - batch.data());
      const size_t t_end = t_start + text.size();
      if (!text.empty() && cursor < t_end) {
        source = text;
        source_start = t_start;
        source_end = t_end;
      }
    }
    break;
  }
  if (source.empty()) return false;
  const size_t measure_from = cursor > source_start ? cursor - source_start : 0;
  const uint32_t episode = Episode(base);
  if (!REXCVAR_QUERY(bool, gta4_native_vector_fonts)) {
#ifdef __ANDROID__
    static std::atomic<unsigned> rejects{0};
    if (rejects.fetch_add(1, std::memory_order_relaxed) < 24) {
      char head[97] = {};
      const size_t n = std::min<size_t>(source.size(), 96);
      for (size_t i = 0; i < n; ++i) {
        const unsigned char c = static_cast<unsigned char>(source[i]);
        head[i] = (c >= 32 && c < 127) ? char(c) : '?';
      }
      __android_log_print(ANDROID_LOG_WARN, "zh-full",
                          "reject episode=%u symbol=%u cvar=%d bytes=%zu text=%s",
                          episode, Read32(base, kGlyphState + 44),
                          int(REXCVAR_QUERY(bool, gta4_native_vector_fonts)), source.size(),
                          head);
    }
#endif
    return false;
  }
  std::string slice_storage;
  std::string tmpl_storage;
  std::string matched_full;
  bool fragment = false;
  // The episodes share English frontend labels with the base game. Only
  // bypass its translation table for already localized episode text.
  if (episode > 2) return false;
  const std::string_view visible = source.substr(measure_from);
  const bool direct_dlc = episode != 0 && IsDlcChinese(visible, *data);
  std::optional<Entry> hit;
  if (direct_dlc) {
    hit = Entry{source, visible, 0, 0};
    if (!IsSubtitleText(source)) {
      for (const auto& submitted : RecentSubmitted()) {
        if (ContainsTokenSpan(submitted, source)) {
          matched_full = submitted;
          fragment = matched_full != source;
          break;
        }
      }
    }
  } else {
    // Never try to resolve a broken pair as an English sentence fragment.
    if (episode != 0 && std::any_of(visible.begin(), visible.end(),
                                   [](unsigned char ch) { return ch >= kLeadBase; }))
      return false;
    hit = LookupEnglishOrTemplate(*data, source, tmpl_storage);
    if (hit && hit->chinese == source) return false;
  }
  if (!hit) {
    // Wrapped line fragment: the engine split a full submitted sentence at
    // spaces before reaching the batch, so no full string matches. Trace the
    // fragment back to a recently submitted HUD sentence and cut the matching
    // proportional slice of its Chinese translation for this line.
    const auto recent = RecentSubmitted();
    for (const auto& full_raw : recent) {
      std::string_view full_trim = full_raw;
      while (!full_trim.empty() && full_trim.front() == ' ') full_trim.remove_prefix(1);
      while (!full_trim.empty() && full_trim.back() == ' ') full_trim.remove_suffix(1);
      if (full_trim == source) return false;
    }
    for (const auto& full_raw : recent) {
      std::string_view full = full_raw;
      while (!full.empty() && full.front() == ' ') full.remove_prefix(1);
      while (!full.empty() && full.back() == ' ') full.remove_suffix(1);
      if (full.size() <= source.size() || full.size() > 2048) continue;
      // Compare with zero-width '~' commands removed so fragments stay
      // alignable whether or not the engine kept the commands inline.
      // Preserve a word boundary on '~n~' so two-speaker lines split at '~n~'
      // ("-Hi.~n~-Niko...") stay matchable on both halves.
      std::string vf, vs;
      std::vector<size_t> vf_start, vf_len;
      for (size_t p = 0; p < full.size();) {
        const Token t = NextToken(full, p, data);
        if (t.kind == TokenKind::kEnd || !t.bytes) break;
        if (t.kind == TokenKind::kCommand) {
          if (t.force_wrap && !vf.empty() && vf.back() != ' ') {
            vf += ' ';
            vf_start.push_back(p - t.bytes);
            vf_len.push_back(t.bytes);
          }
          continue;
        }
        const size_t at = p - t.bytes;
        for (size_t i = 0; i < t.bytes; ++i) {
          vf += full[at + i];
          vf_start.push_back(at + i);
          vf_len.push_back(1);
        }
      }
      for (size_t p = 0; p < source.size();) {
        const Token t = NextToken(source, p, data);
        if (t.kind == TokenKind::kEnd || !t.bytes) break;
        if (t.kind == TokenKind::kCommand) {
          if (t.force_wrap && !vs.empty() && vs.back() != ' ') vs += ' ';
          continue;
        }
        vs.append(source, p - t.bytes, t.bytes);
      }
      while (!vs.empty() && vs.back() == ' ') vs.pop_back();
      if (vs.size() < 2 || vs.size() >= vf.size()) continue;
      size_t at = 0, found = std::string::npos;
      while (true) {
        at = vf.find(vs, at);
        if (at == std::string::npos) break;
        const bool head_ok = at == 0 || vf[at - 1] == ' ';
        const size_t e = at + vs.size();
        const bool tail_ok = e == vf.size() || vf[e] == ' ';
        if (head_ok && tail_ok) { found = at; break; }
        at += 1;
      }
      if (found == std::string::npos) continue;
      std::string full_tmpl_storage;
      auto full_hit = LookupEnglishOrTemplate(*data, full, full_tmpl_storage);
      if (!full_hit) continue;
      const size_t begin = vf_start[found];
      const size_t end = vf_start[found + vs.size() - 1] + vf_len[found + vs.size() - 1];
      std::string slice = SliceChinese(full, full_hit->chinese, begin, end, *data);
      if (slice.empty()) continue;
      slice_storage = std::move(slice);
      hit = Entry{source, slice_storage, full_hit->key_hash, full_hit->table_idx};
      matched_full = std::string(full);
      fragment = true;
      break;
    }
  }
  if (!hit) {
#ifdef __ANDROID__
    static std::atomic<unsigned> misses{0};
    static std::mutex miss_mutex;
    static std::unordered_set<uint64_t> seen;
    const uint64_t h = XXH64(source.data(), source.size(), 0);
    bool fresh = false;
    {
      std::lock_guard<std::mutex> lock(miss_mutex);
      if (seen.size() < 200 && seen.insert(h).second) fresh = true;
    }
    if (fresh && misses.fetch_add(1, std::memory_order_relaxed) < 200) {
      char head[97] = {};
      const size_t n = std::min<size_t>(source.size(), 96);
      for (size_t i = 0; i < n; ++i) {
        const unsigned char c = static_cast<unsigned char>(source[i]);
        head[i] = (c >= 32 && c < 127) ? char(c) : '?';
      }
      __android_log_print(ANDROID_LOG_WARN, "zh-full",
                          "miss bytes=%zu text=%s", source.size(), head);
    }
#endif
    return false;
  }

  // If retail already drew leading icon commands (before `cursor`), drop the
  // matching prefix from `chinese_run` so the icon is not drawn twice.
  std::string_view chinese_run = hit->chinese;
  if (!direct_dlc) {
    for (std::string_view icon_tok : leading_icons) {
      if (chinese_run.starts_with(icon_tok)) {
        chinese_run.remove_prefix(icon_tok.size());
      }
    }
  }
  if (chinese_run.empty()) return false;

  // Measure only the visible retail characters starting at `cursor`: leading
  // '~' commands (and any icons retail already drew before `cursor`) take no
  // advance in the remaining span, while inline icons after `cursor` do.
  float width = 0;
  for (size_t p = measure_from; p < source.size();) {
    const Token t = NextToken(source, p);
    if (t.kind == TokenKind::kEnd || !t.bytes) break;
    if (t.kind == TokenKind::kCommand || t.kind == TokenKind::kPadIcon) {
      const uint32_t sym = GTA4_ZhFullLookupIconToken(
          ctx, base, source.substr(p - t.bytes, t.bytes));
      if (sym) width += GTA4_ZhFullSymbolAdvance(base, sym);
      continue;
    }
    if (!direct_dlc && (t.kind != TokenKind::kAscii || t.byte < 32)) continue;
    // Match the space reserved by retail for the raw bytes. The replacement
    // renderer separately measures each pair as one glyph.
    for (const unsigned char byte : source.substr(p - t.bytes, t.bytes)) {
      if (byte < 32) continue;
      PPCContext measure = ctx;
      measure.r3.u64 = uint64_t(byte) - 32;
      measure.r4.u64 = 1;
      __imp__sub_821F1588(measure, base);
      const float advance = float(measure.f1.f64);
      if (advance > 0) width += advance;
    }
  }
  if (!(width > 0 && width <= 2.0f)) {
    if (!direct_dlc) return false;
    width = 0;
  }

#ifdef __ANDROID__
  // Diagnostic: log the matched fragment/slice so the hint segment mapping is
  // visible on device (limited to a handful of distinct sources).
  {
    static std::mutex flog_mutex;
    static std::unordered_set<uint64_t> flog_seen;
    const uint64_t fkey = XXH64(chinese_run.data(), chinese_run.size(), fragment ? 1 : 0) ^
                          (XXH64(source.data(), source.size(), 2) >> 1);
    bool flog_fresh = false;
    {
      std::lock_guard<std::mutex> lock(flog_mutex);
      flog_fresh = flog_seen.size() < 64 && flog_seen.insert(fkey).second;
    }
    if (flog_fresh) {
      char src[97] = {}, slc[97] = {};
      const size_t sn = std::min<size_t>(source.size(), 96);
      for (size_t i = 0; i < sn; ++i) {
        const unsigned char c = static_cast<unsigned char>(source[i]);
        src[i] = (c >= 32 && c < 127) ? char(c) : '?';
      }
      size_t si = 0;
      for (size_t p = 0; p < chinese_run.size() && si + 2 < sizeof(slc);) {
        const Token t = NextToken(chinese_run, p, data);
        if (t.kind == TokenKind::kEnd || !t.bytes) break;
        if (t.kind == TokenKind::kAscii) slc[si++] = (t.byte >= 32 && t.byte < 127) ? char(t.byte) : '?';
        else if (t.kind == TokenKind::kCommand || t.kind == TokenKind::kPadIcon) {
          slc[si++] = '<'; slc[si++] = 'C'; slc[si++] = '>';
        } else { slc[si++] = '#'; }
      }
      __android_log_print(ANDROID_LOG_WARN, "zh-full",
                          "frag=%d src='%s' slice_units=%zu slice='%s' width=%.4f",
                          int(fragment), src, size_t(0), slc, double(width));
    }
  }
#endif

  Run run{chinese_run, width, float(ctx.f2.f64)};
  const std::string_view submitted = fragment ? std::string_view(matched_full) : source;
  run.subtitle = IsSubtitleText(submitted);
  run.direct_dlc = direct_dlc;
  uint8_t justify = 0;
  if (LookupSubmittedJustify(submitted, justify)) {
    run.align = (justify == 1 || justify == 3)
                    ? AlignMode::kLeft
                    : (justify == 2 ? AlignMode::kRight : AlignMode::kCenter);
  } else {
    run.align = fragment ? AlignMode::kLeft : AlignMode::kCenter;
  }
  run.guest_source = start + uint32_t(source_start);
  run.guest_source_len = uint32_t(source.size());
  auto* previous = drawing;
  drawing = &run;
  if (direct_dlc) {
    // Retail skips cell 208 before calling the quad hook. The first byte
    // of a Chinese pair often maps there. Ask for a visible glyph's box in
    // a private context; the quad hook replaces it with the whole run.
    PPCContext probe = ctx;
    probe.r5.u64 = 'A' - 32;
    __imp__sub_821F1EE0(probe, base);
  } else {
    __imp__sub_821F1EE0(ctx, base);
  }
  drawing = previous;
  // Skip to the end of the source record (`source_end - 1`, NOT `pos + size - 1`)
  // so leading commands consumed before `pos` never overshoot the NUL terminator.
  if (run.drawn) ctx.r28.u64 = start + source_end - 1;
  return run.drawn;
}

extern "C" void sub_821F1EE0(PPCContext& ctx, uint8_t* base) {
  if (gta4::zh_full::batch_start && DrawFullLabel(ctx, base)) return;
  if (gta4::zh_menu::batch_start &&
      (ctx.r5.u32 == 'N' - 32 || ctx.r5.u32 == 'S' - 32 || ctx.r5.u32 == 'G' - 32) &&
      DrawMenuLabel(ctx, base)) return;
  if (!Enabled() || !Readable(base, kGlyphState, 48)) {
    __imp__sub_821F1EE0(ctx, base);
    return;
  }
  const uint32_t font = Read8(base, kGlyphState + 37);
  const uint32_t bank = Read8(base, kGlyphState + 33);
  const uint32_t symbol = Read32(base, kGlyphState + 44);
  const uint32_t character = ctx.r5.u32 & 255;
  const uint32_t episode = Episode(base);
  const auto logical = policy::LogicalAtlas(font);
  // r5 contains the character minus 32 (wrapped to a byte), not a glyph ID.
  const uint32_t lookup = kLookup + policy::GlyphLookupOffset(font, bank, character);
  uint32_t cell = UINT32_MAX;
  if (font <= 2 && bank <= 2 && !symbol && Readable(base, lookup, 1)) {
    cell = Read8(base, lookup);
    if (!Read8(base, kGlyphState + 36) && character == 63)
      cell = 208;
  }
  const uint64_t id = next_event.fetch_add(1, std::memory_order_relaxed);
  const GlyphScope scope(id);
  if (glyphs.Take(fmt::format("{}:{}:{}:{}:{}", episode, font, bank, cell, symbol), 1024,
                  "glyph-dispatch")) {
    const auto profile = policy::ProfileHint(episode, logical);
    const auto& atlas = Manifest(profile, logical);
    std::string face = symbol ? "controller-or-special-symbol" : "stock-contour-or-unmapped-cell";
    std::string font_sha = "none";
    bool fallback = false;
    for (const auto& candidate : atlas.faces) {
      if (cell < candidate.first || cell >= candidate.last)
        continue;
      fallback = candidate.fallback.contains(cell);
      face = fallback ? "stock-contour-fallback" : candidate.filename;
      font_sha = fallback ? "none" : candidate.sha;
      break;
    }
    REXLOG_INFO(
        "gta4-font-selection: point=glyph-dispatch event={} frame={} episode={} "
        "font-id={} atlas=font{} bank={} cell={} codepoint-byte={} symbol={} "
        "owner={:08X} profile-hint={} manifest-valid={} atlas-png-hash={:016X} "
        "source-face={} source-sha256={} stock-fallback={} evidence=retail-glyph-lookup "
        "gpu-verified=false",
        id, Frame(base), episode, font, logical, policy::Bank(bank), cell, (character + 32) & 255u,
        symbol, Owner(base, font), profile, atlas.valid, atlas.png_hash, face, font_sha, fallback);
  }
  __imp__sub_821F1EE0(ctx, base);
}

void GTA4_FontSelectionTraceBinding(uint32_t logical, uint32_t owner, uint32_t texture,
                                    uint32_t stage) {
  if (!Enabled() || !logical)
    return;
  if (!bindings.Take(fmt::format("{}:{:08X}:{:08X}:{}", logical, owner, texture, stage), 128,
                     "texture-binding"))
    return;
  REXLOG_INFO(
      "gta4-font-selection: point=texture-binding glyph-event={} atlas=font{} "
      "owner={:08X} texture={:08X} stage={} evidence=actual-native-set-texture "
      "gpu-image-source=vector-font-capture-log",
      active_glyph, logical, owner, texture, stage);
}
