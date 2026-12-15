// Verify ZHFL0006 indices, atlas coordinates and lookup tables.
#include <rex/graphics/gta4_native/zh_full.h>
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <string_view>
#include <vector>
using namespace gta4::zh_full;

static void expect_zh(std::string_view got, const char* want, size_t n, const char* label) {
  assert(got.size() == n);
  assert(got == std::string_view(want, n));
  std::printf("  %-34s OK\n", label);
}

int main(int argc, char** argv) {
  const char* path = argc > 1 ? argv[1] : "out/zh_full/zh_data.bin";
  _putenv_s("LIBERTY_ZH_FULL", path);
  const Data* d = Data::Load();
  assert(d && "pack must load");
  std::printf("pack: %zu keys, %zu english, %zu tables, %zu glyph slots (max index %u)\n",
              d->key_count(), d->english_count(), d->table_count(), d->glyph_count(),
              d->max_index());
  assert(d->key_count() == 57630);
  assert(d->english_count() >= 29676);
  assert(d->table_count() == 524);

  // The two wrapped lines of Roman's opening dialogue share the screen center.
  assert(IsSubtitleText(
      "~z~Drive us to our place on Mohawk, it's just up the road. I'll let you know when we're there."));
  assert(IsSubtitleText("  ~z~A second line"));
  assert(!IsSubtitleText("Move ~z~ the radar"));
  assert(!IsSubtitleText("New Game"));
  assert(IsDlcChinese("~z~\x80\x93 GTA IV 4~n~\x80\x93", *d));
  assert(!IsDlcChinese("~z~GTA IV 4~n~", *d));
  assert(!IsDlcChinese("\x80\x93\x80", *d));
  assert(ContainsTokenSpan("~z~\x80\x93~n~\x80\x93", "\x80\x93"));
  assert(!ContainsTokenSpan("\x80\x93\x80\x93", "\x93\x80"));
  for (float width : {0.31f, 0.16f}) {
    assert(std::abs(SubtitleLineLeft(width) + width * 0.5f - 0.5f) < 0.0001f);
  }
  // Short bottom prompt from the TBoGT HUD, with 1.15x font scaling.
  for (float width : {0.0184f, 0.0446f, 0.21f}) {
    const float left = AnchoredLineLeft(AlignMode::kCenter, 0.4908f, 0.0184f, width);
    assert(std::abs(left + width * 0.5f - 0.5f) < 0.0001f);
    const float right = AnchoredLineLeft(AlignMode::kRight, 0.8881f, 0.0683f, width);
    assert(std::abs(right + width - 0.9564f) < 0.0001f);
    assert(AnchoredLineLeft(AlignMode::kLeft, 0.0705f, 0.0747f, width) == 0.0705f);
  }
  for (std::string_view label : {"Map", "Brief", "Stats", "Controls", "Audio",
                                 "Display", "Game", "MOVE", "SELECT", "BACK"}) {
    assert(!IsDlcChinese(label, *d));
    const auto translated = d->LookupEnglish(label);
    assert(translated && IsDlcChinese(translated->chinese, *d));
  }

  // --- 1. sparse index space ------------------------------------------------
  for (std::string_view code : {"MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"}) {
    std::string storage;
    const std::string source = std::string(code) + "  /  22:02  /  $500";
    const auto result = d->LookupTemplate(source, storage);
    assert(result && IsDlcChinese(result->chinese, *d));
    assert(result->chinese.substr(4) == std::string_view(source).substr(3));
  }
  assert(d->glyph_count() >= 3594u);
  assert(d->max_index() == d->glyph_count() - 1);
  unsigned idx = 0;
  for (unsigned i : {1448u, 1842u, 3309u, 3328u, 3495u, unsigned(d->max_index())}) {
    const unsigned lead = 0x80 + (i >> 7), trail = 0x80 + (i & 127);
    assert(d->DecodeGlyph(uint8_t(lead), uint8_t(trail), idx) && idx == i);
  }
  // "Audio" lives at indices 3309/3328 and used to be rejected outright.
  for (unsigned i : {3309u, 3328u}) {
    const unsigned lead = 0x80 + (i >> 7), trail = 0x80 + (i & 127);
    assert(d->DecodeGlyph(uint8_t(lead), uint8_t(trail), idx));
    assert(d->slot(idx) && d->slot(idx)->ink && d->ink(idx));
    unsigned ink_pixels = 0;
    for (unsigned k = 0; k < kCell * kCell; ++k) if (d->ink(i)[k] > 80) ++ink_pixels;
    assert(ink_pixels > 40);
    std::printf("  glyph idx=%u above the old 3129 ceiling, ink=%u\n", i, ink_pixels);
  }
  assert(!d->DecodeGlyph(uint8_t(0x80 + (4000 >> 7)), uint8_t(0x80 + (4000 & 127)), idx));
  assert(!d->DecodeGlyph('A', 'B', idx));

  // --- 2. cell geometry -----------------------------------------------------
  const CellUV first = CellGeometry(0, 0);
  const CellUV last = CellGeometry(kAtlasExtent - kCell, kAtlasExtent - kCell);
  assert(std::fabs(first.du - float(kCell) / 2048.0f) < 1e-6f);
  // Exactness matters: with 1/GRID the step is too large by up to a pixel per
  // cell and the last cell runs off the atlas.
  assert(std::fabs(first.du * 2048.0f - float(kCell)) < 1e-3f);
  assert(std::fabs(last.u0 - (kAtlasExtent - kCell) / 2048.0f) < 1e-6f);
  assert(last.u0 + last.du <= 1.0f);
  std::printf("  cell UV step = %.9f (%u/2048), highest edge %.6f\n",
              first.du, kCell, last.u0 + last.du);

  // --- 3. every glyph in every atlas ---------------------------------------
  // Each glyph lives in exactly one atlas, so the per-atlas totals must add up
  // to the whole repertoire: no glyph is duplicated into a retail block.
  std::vector<uint8_t> atlas(size_t(kAtlasExtent) * kAtlasExtent, 0);
  size_t total_baked = 0;
  for (unsigned atlas_index = 0; atlas_index < kFontCount; ++atlas_index) {
    std::fill(atlas.begin(), atlas.end(), uint8_t(0));
    const bool populated = d->Populate(atlas, atlas_index);
    const auto baked = std::count_if(atlas.begin(), atlas.end(), [](uint8_t v) { return v > 0; });
    size_t glyphs = 0;
    for (unsigned i = 0; i < d->glyph_count(); ++i) {
      const Slot* s = d->slot(i);
      if (s->ink && s->font == atlas_index) ++glyphs;
    }
    std::printf("  Populate(font%u): %zu glyphs, %zu ink pixels\n",
                atlas_index + 1, glyphs, size_t(baked));
    if (atlas_index == 0 || atlas_index == 2) {
      assert(populated && glyphs > 0 && baked > 1000);
    } else {
      assert(!populated && glyphs == 0 && baked == 0);
    }
    total_baked += glyphs;
  }
  assert(total_baked >= 3128);  // no duplication: all referenced + frontend glyphs in permanent font1+font3
  assert(!d->Populate(atlas, kFontCount));

  // Slots must be unique WITHIN an atlas (the same cell may exist in another).
  std::vector<uint8_t> used(size_t(kFontCount) * kAtlasExtent * kAtlasExtent, 0);
  unsigned nonempty = 0;
  for (unsigned i = 0; i < d->glyph_count(); ++i) {
    const Slot* s = d->slot(i);
    assert(s);
    if (!s->ink) continue;
    assert(s->font < kFontCount);
    assert(s->px + kCell <= kAtlasExtent && s->py + kCell <= kAtlasExtent);
    // Tiles must sit inside ONE 128px retail block: no straddling its border.
    assert((s->px % 128) + kCell <= 128 && (s->py % 128) + kCell <= 128);
    const size_t cell = (size_t(s->font) * kAtlasExtent + s->py) * kAtlasExtent + s->px;
    assert(!used[cell]);
    used[cell] = 1;
    ++nonempty;
  }
  assert(total_baked == nonempty);
  assert(d->LookupEnglish("Roman") && d->LookupEnglish("Roman")->chinese == "Roman");
  assert(d->LookupEnglish("Advanced") && d->LookupEnglish("Advanced")->chinese != "Advanced");
  std::string tmpl_buf;
  auto dd = d->LookupTemplate("Draw Distance (1.0x)", tmpl_buf);
  assert(dd && dd->chinese != "Draw Distance (1.0x)" &&
         dd->chinese.find("1.0x") != std::string_view::npos);
  std::printf("  %u glyphs on %u distinct cells, %u separator\n",
              nonempty, kGrid * kGrid, 1u);
  assert(nonempty >= 3128 && nonempty == total_baked);

  // --- text mapping ---------------------------------------------------------
  auto e = d->LookupEnglish("New Game");
  assert(e);
  auto k = d->LookupKey(d->TableName(e->table_idx), e->key_hash);
  assert(k && k->chinese == e->chinese);
  expect_zh(k->chinese, "\x8B\xA8\x8E\xB2\x89\xB0", 6, "New Game key/eng agree");
  e = d->LookupEnglish("Start");
  assert(e);
  expect_zh(e->chinese, "\x88\x8E\x86\xAA", 4, "Start (kai shi)");
  assert(!d->LookupEnglish("this string does not exist 9f8a7b6c"));
  assert(!d->LookupKey("NOPE", 0x1234));

  // --- 4. ASCII addressing --------------------------------------------------
  const uint8_t a = d->ascii_cell(0, 'A'), z = d->ascii_cell(0, 'z');
  const uint8_t zero = d->ascii_cell(0, '0');
  assert(a != kNoAsciiCell && z != kNoAsciiCell && zero != kNoAsciiCell);
  assert(a < 256 && z < 256 && zero < 256);
  assert(d->ascii_cell(0, 0x03) == kNoAsciiCell);  // unmapped control byte
  assert(d->ascii_cell(kFontCount, 'A') == kNoAsciiCell);
  for (unsigned f = 0; f < kFontCount; ++f) {
    unsigned mapped = 0;
    for (unsigned c = 0; c < 256; ++c)
      if (d->ascii_cell(f, uint8_t(c)) != kNoAsciiCell) ++mapped;
    std::printf("  font%u ASCII cells addressable: %u\n", f + 1, mapped);
  }

  std::printf("PASS ZHFL0006: sparse indices, %u/2048 UV, block-aligned tiles, ASCII map\n",
              kCell);
  return 0;
}
