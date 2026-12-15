#!/usr/bin/env python3
"""Pack locally supplied GTA IV Chinese text and font data for Android.

Text by GTA4 无名汉化组, Xbox 360 revision by 一串猫. The US English GXT
provides lookup keys. The Chinese GXT supplies the original translated bytes.
See docs/android/BUILDING.md for the inputs and the offline decoder.

ZHFL0006 uses sparse glyph indices and stores each glyph in a 21px tile inside
an unused 128px region of one atlas. See zh_full.h for the binary layout.
"""
from __future__ import annotations

import argparse
import struct
import sys
import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ZH_ROOT = Path("D:/gta-tools/pal/zh")
US_GXT = Path("D:/gta-tools/usa/out/text/american.gxt")
PROBE = ROOT / "out/build/qa-zh/probe.exe"
RAW = ROOT / "out/build/qa-zh/zh_fonts.raw"
CACHE = ROOT / "out/zh_full"
OUT = ROOT / "out/zh_full"
ATLASES = [ROOT / f"LibertyRecompLib/font_atlases/font{n}.png" for n in (1, 2, 3)]

CELL = 21                # 128/21 = 6 -> 36 cells inside one free 128px block
INK = 19                 # glyph box inside the cell, 1px margin each side
ATLAS_EXTENT = 2048
BLOCK = 128              # retail glyph cell; a glyph quad samples its WHOLE block
GRID = ATLAS_EXTENT // CELL
MAGIC = b"ZHFL0006"

REC_BASE, REC_STRIDE, DXT_BASE = 0xA100, 48, 0x40000
SEPARATOR_INDEX = 17     # 0x8091, present in the text but has no glyph record


def parse_gxt(buf: bytes) -> dict[tuple[bytes, int], bytes]:
    def u32(i: int) -> int:
        return int.from_bytes(buf[i:i + 4], "little")
    out: dict[tuple[bytes, int], bytes] = {}
    for i in range(u32(8) // 12):
        name, p = struct.unpack_from("<8sI", buf, 12 + 12 * i)
        p += 8 if i else 0
        size = u32(p + 4)
        for idx, h in struct.iter_unpack("<II", buf[p + 8:p + 8 + size]):
            j = p + 16 + size + idx
            out[name.rstrip(b"\0"), h] = buf[j:buf.index(b"\0", j)]
    return out


def text_indices(strings: list[bytes]) -> dict[int, int]:
    """Every double-byte index the text references, with occurrence counts."""
    seen: dict[int, int] = {}
    for s in strings:
        i, n = 0, len(s)
        while i < n:
            c = s[i]
            if c == 0x7E:
                close = s.find(b"~", i + 1)
                i = (close + 1) if close >= 0 else n
                continue
            if c >= 0x80 and i + 1 < n and s[i + 1] >= 0x80:
                idx = ((c - 0x80) << 7) | (s[i + 1] - 0x80)
                seen[idx] = seen.get(idx, 0) + 1
                i += 2
                continue
            i += 1
    return seen


def parse_fonts_dat(path: Path) -> dict[int, list[int]]:
    """font id -> [MAP] cell order (character byte per cell)."""
    if not path.is_file():
        return {}
    out: dict[int, list[int]] = {}
    fid: int | None = None
    sec: str | None = None
    for raw in path.read_text(encoding="cp1252", errors="replace").splitlines():
        line = raw.split("#", 1)[0].split("//", 1)[0].strip()
        if not line:
            continue
        if line.startswith("[") and line.endswith("]"):
            sec = line[1:-1]
            if sec.startswith("/"):
                sec = None
            continue
        if sec == "FONT_ID":
            fid = int(line, 10)
            out.setdefault(fid, [])
            continue
        if sec == "MAP" and fid is not None:
            out[fid].extend(int(v, 10) for v in line.replace(",", " ").split())
    return out


def read_png_alpha(path: Path) -> bytearray:
    b = path.read_bytes()
    assert b[:8] == b"\x89PNG\r\n\x1a\n"
    i, idat = 8, bytearray()
    w = h = None
    while i < len(b):
        ln = struct.unpack_from(">I", b, i)[0]
        typ = b[i + 4:i + 8]
        if typ == b"IHDR":
            w, h, bd, ct = struct.unpack_from(">IIBB", b, i + 8)
            assert bd == 8 and ct == 6, (path, bd, ct)
        elif typ == b"IDAT":
            idat += b[i + 8:i + 8 + ln]
        elif typ == b"IEND":
            break
        i += 12 + ln
    raw = zlib.decompress(bytes(idat))
    stride, bpp = w * 4, 4
    out = bytearray(w * h)
    prev = bytearray(stride)
    pos = 0
    for y in range(h):
        f = raw[pos]; pos += 1
        line = bytearray(raw[pos:pos + stride]); pos += stride
        if f == 2:
            for x in range(stride):
                line[x] = (line[x] + prev[x]) & 255
        elif f != 0:
            for x in range(stride):
                a = line[x - bpp] if x >= bpp else 0
                bb = prev[x]
                c = prev[x - bpp] if x >= bpp else 0
                if f == 1:
                    line[x] = (line[x] + a) & 255
                elif f == 3:
                    line[x] = (line[x] + ((a + bb) >> 1)) & 255
                else:
                    pp = a + bb - c
                    pa, pb, pc = abs(pp - a), abs(pp - bb), abs(pp - c)
                    pr = a if pa <= pb and pa <= pc else (bb if pb <= pc else c)
                    line[x] = (line[x] + pr) & 255
        prev = line
        out[y * w:(y + 1) * w] = line[3::4]
    return out


def atlas_alpha(font: int) -> bytearray:
    cached = CACHE / f"font{font}.alpha.bin"
    if cached.is_file() and cached.stat().st_size == ATLAS_EXTENT * ATLAS_EXTENT:
        return bytearray(cached.read_bytes())
    print(f"  decoding font{font}.png (cached afterwards)", flush=True)
    alpha = read_png_alpha(ATLASES[font - 1])
    CACHE.mkdir(parents=True, exist_ok=True)
    cached.write_bytes(alpha)
    return alpha


def free_blocks(alpha: bytearray) -> list[tuple[int, int]]:
    """Retail 128px blocks with NO ink at all.

    A retail glyph quad samples its entire 128px block, so Chinese ink placed
    anywhere inside a used block leaks into that English glyph (the speckles
    seen around 'Marketplace'). Only fully ink-free blocks are safe, and those
    are the tail rows the retail font never addresses.
    """
    grid = ATLAS_EXTENT // BLOCK
    free = []
    for by in range(grid):
        for bx in range(grid):
            ink = False
            for y in range(by * BLOCK, by * BLOCK + BLOCK):
                row = y * ATLAS_EXTENT + bx * BLOCK
                for x in range(BLOCK):
                    if alpha[row + x] > 24:
                        ink = True
                        break
                if ink:
                    break
            if not ink:
                free.append((bx, by))
    return free


def block_pool(blocks: list[tuple[int, int]]) -> list[tuple[int, int]]:
    """Pixel top-left corners of CELL x CELL tiles inside free 128px blocks.

    Positions are absolute atlas pixels, never a global CELL grid: 2048 is not
    a multiple of 21, so a uniform grid drifts against the 128px block borders
    and tiles end up straddling a neighbour's ink.
    """
    per = BLOCK // CELL
    cells = []
    for bx, by in blocks:
        for iy in range(per):
            for ix in range(per):
                cells.append((bx * BLOCK + ix * CELL, by * BLOCK + iy * CELL))
    return cells


raw_global = b""


def glyph_rect(index: int) -> tuple[int, int, int, int, int, int, int, int] | None:
    rec = REC_BASE + REC_STRIDE * index
    if rec + REC_STRIDE > len(raw_global):
        return None
    t = struct.unpack_from(">I8f", raw_global, rec)
    if not t[0]:
        return None
    a, b, c, d = (round(x * 2048) for x in t[1:5])
    u, v = (round(x * 2048) for x in t[7:9])
    x, y = u + (a - 2) // 4, v + (b - 2) // 4
    w, h = (c - a + 4) // 4, (d - b + 4) // 4
    return (x, y, w, h, a, b, c, d)


def coverage(px: int, py: int) -> int:
    x, y = px >> 2, py >> 2
    macro = ((x >> 5) + (y >> 5) * 16) << 10
    micro = ((x & 7) + ((y & 14) << 2)) << 3
    off = macro + ((micro & ~15) << 1) + (micro & 15) + ((y & 1) << 4)
    addr = ((off & ~511) << 3) + ((y & 16) << 7) + ((off & 448) << 2)
    addr += (((((y & 8) >> 2) + (x >> 3)) & 3) << 6) + (off & 63)
    p = DXT_BASE + addr
    a, b = raw_global[p + 1], raw_global[p]
    idx = 0
    for i in range(6):
        idx |= raw_global[(p + i + 2) ^ 1] << (8 * i)
    c = (idx >> (3 * ((py & 3) * 4 + (px & 3)))) & 7
    if c < 2:
        return b if c == 0 else a
    if a > b:
        return ((8 - c) * a + (c - 1) * b) // 7
    if c >= 6:
        return 0 if c == 6 else 255
    return ((6 - c) * a + (c - 1) * b) // 5


def rasterise(rect: tuple[int, int, int, int, int, int, int, int]) -> bytearray:
    """Box-filter the source glyph into its em-square position inside CELL x CELL.

    Preserves the raw (a, b, c, d) placement metrics from fonts.xtd so
    punctuation (e.g. '。', '，', '、', '—') keeps its bottom-left / baseline
    position and proportion instead of being stretched to fill the full cell.
    """
    x, y, w, h, a, b, c, d = rect
    assert 0 <= x < x + w <= 2048 and 0 <= y < y + h <= 2048, rect
    src = [coverage(x + dx, y + dy) for dy in range(h) for dx in range(w)]
    tile = bytearray(CELL * CELL)
    inset = (CELL - INK) // 2
    em_x0, em_w = 2, 124
    em_y0, em_h = 2, 140
    tx0 = max(0, min(CELL - 1, inset + round((a - em_x0) * INK / em_w)))
    tx1 = max(tx0 + 1, min(CELL, inset + round((c - em_x0) * INK / em_w)))
    ty0 = max(0, min(CELL - 1, inset + round((b - em_y0) * INK / em_h)))
    ty1 = max(ty0 + 1, min(CELL, inset + round((d - em_y0) * INK / em_h)))
    tw, th = tx1 - tx0, ty1 - ty0
    for dy in range(th):
        sy0 = (dy * h) // th
        sy1 = max(sy0 + 1, ((dy + 1) * h) // th)
        for dx in range(tw):
            sx0 = (dx * w) // tw
            sx1 = max(sx0 + 1, ((dx + 1) * w) // tw)
            total = count = 0
            for yy in range(sy0, sy1):
                base = yy * w
                for xx in range(sx0, sx1):
                    total += src[base + xx]
                    count += 1
            if count:
                tile[(ty0 + dy) * CELL + (tx0 + dx)] = total // count
    return tile


def main() -> int:
    global raw_global
    ap = argparse.ArgumentParser()
    ap.add_argument("--raw", type=Path, nargs="?", const=RAW, help="decoded fonts.xtd")
    ap.add_argument("--zh-root", type=Path, default=ZH_ROOT)
    ap.add_argument("--us-gxt", type=Path, default=US_GXT)
    ap.add_argument("--out-dir", type=Path, default=OUT)
    args = ap.parse_args()
    zh_gxt = args.zh_root / "text/american.gxt"
    fonts_dat = args.zh_root / "data/fonts.dat"
    xtd = args.zh_root / "textures/fonts.xtd"
    font_inputs = (args.raw,) if args.raw else (PROBE, xtd)
    for p in (zh_gxt, args.us_gxt, fonts_dat, *font_inputs, *ATLASES):
        if not p.is_file():
            print(f"missing input: {p}", file=sys.stderr)
            return 1

    # --- text: (table,key) -> chinese bytes --------------------------------
    us, zh = parse_gxt(args.us_gxt.read_bytes()), parse_gxt(zh_gxt.read_bytes())
    common = sorted(us.keys() & zh.keys())
    assert len(us) == len(zh) == len(common) == 57630, (len(us), len(zh), len(common))

    tables = sorted({name for name, _ in common})
    table_idx = {name: i for i, name in enumerate(tables)}
    assert len(tables) <= 65535

    blob = bytearray()

    def add_blob(v: bytes) -> tuple[int, int]:
        off = len(blob)
        blob.extend(v)
        return off, len(v)

    key_records: list[tuple[int, int, int, int]] = []
    for name, h in common:
        off, ln = add_blob(zh[name, h])
        key_records.append((table_idx[name], h, off, ln))
    key_records.sort(key=lambda r: (r[0], r[1]))

    eng_to_zh: dict[bytes, bytes] = {}
    eng_meta: dict[bytes, tuple[int, int]] = {}
    for name, h in common:
        e, z = us[name, h], zh[name, h]
        if e == z or e in eng_to_zh:
            continue
        eng_to_zh[e] = z
        eng_meta[e] = (table_idx[name], h)
    eng_records: list[tuple[int, int, int, int, bytes]] = []
    for e, z in sorted(eng_to_zh.items()):
        off, ln = add_blob(z)
        ti, h = eng_meta[e]
        eng_records.append((off, ln, h, ti, e))

    # --- glyph records ------------------------------------------------------
    if args.raw:
        raw_global = args.raw.read_bytes()
    else:
        import subprocess
        raw_global = subprocess.check_output([str(PROBE), str(xtd), "17"])
    assert len(raw_global) == 0x260000 and raw_global[0x1010:0x1014] == b"M5FT"

    used = text_indices(list(zh.values()))
    # Highest index that either the text uses or the font defines.
    highest = max(used)
    while glyph_rect(highest + 1) is not None:
        highest += 1
    glyph_count = highest + 1
    print(f"text glyph indices     : {len(used)} (max {max(used)})")
    print(f"font glyph records     : {highest + 1} indices 0..{highest}")

    missing = sorted(i for i in used if glyph_rect(i) is None)
    if missing != [SEPARATOR_INDEX]:
        print(f"unexpected missing records: {missing}", file=sys.stderr)
        return 1

    tiles: list[bytearray | None] = []
    for index in range(glyph_count):
        rect = glyph_rect(index)
        tiles.append(None if rect is None else rasterise(rect))

    # --- glyph placement: only ink-free retail blocks, split by frequency ----
    pools = []
    for n in (1, 2, 3):
        blocks = free_blocks(atlas_alpha(n))
        pools.append(block_pool(blocks))
        print(f"font{n} free 128px blocks : {len(blocks)} -> {len(pools[-1])} cells at {CELL}px")
    capacity = sum(len(p) for p in pools)
    need = sum(1 for t in tiles if t is not None)
    print(f"total safe cells       : {capacity} (need {need})")
    if capacity < need:
        print("not enough ink-free retail cells for every glyph", file=sys.stderr)
        return 1

    # Most used glyphs first, so the common case needs one atlas -> one bind.
    order = sorted((i for i, t in enumerate(tiles) if t is not None),
                   key=lambda i: (-used.get(i, 0), i))
    slots: list[tuple[int, int, int, int]] = [(0, 0, 255, 0)] * glyph_count
    per_atlas = [0, 0, 0]
    atlas = 0
    taken = [0, 0, 0]
    for index in order:
        while atlas < 3 and taken[atlas] >= len(pools[atlas]):
            atlas += 1
        if atlas >= 3:
            print("ran out of atlas cells", file=sys.stderr)
            return 1
        px, py = pools[atlas][taken[atlas]]
        taken[atlas] += 1
        per_atlas[atlas] += 1
        slots[index] = (px, py, atlas, 1)
    print(f"glyphs per atlas       : font1={per_atlas[0]} font2={per_atlas[1]} font3={per_atlas[2]}")

    # --- ASCII / digit addressing (fonts.dat [MAP] order) -------------------
    maps = parse_fonts_dat(fonts_dat)
    if sorted(maps) != [0, 1, 2]:
        print(f"fonts.dat font ids are {sorted(maps)}, expected [0, 1, 2]", file=sys.stderr)
        return 1
    ascii_table = bytearray()
    for font_id in (0, 1, 2):
        lookup = bytearray(b"\xff" * 256)
        for cell, code in enumerate(maps[font_id]):
            if cell > 0xFF:
                continue
            if 0 <= code < 256 and lookup[code] == 0xFF:
                lookup[code] = cell
        ascii_table += lookup
        mapped = sum(1 for v in lookup if v != 0xFF)
        print(f"font{font_id + 1} MAP cells        : {len(maps[font_id])} (addressable bytes {mapped})")

    # --- serialize ----------------------------------------------------------
    head = struct.pack("<8sIIIIII", MAGIC, glyph_count, len(key_records),
                       len(eng_records), len(tables), len(blob), 0)
    body = bytearray()
    for px, py, font, ink_flag in slots:
        body += struct.pack("<HHBB", px, py, font, ink_flag)
    for tile in tiles:
        body += bytes(tile) if tile is not None else bytes(CELL * CELL)
    body += ascii_table
    for name in tables:
        body += name[:8].ljust(8, b"\0")
    for ti, h, off, ln in key_records:
        body += struct.pack("<HHIII", ti, 0, h, off, ln)
    for off, ln, h, ti, _ in eng_records:
        body += struct.pack("<IIIHH", off, ln, h, ti, 0)
    for _, _, _, _, e in eng_records:
        body += e + b"\0"
    body += blob
    args.out_dir.mkdir(parents=True, exist_ok=True)
    (args.out_dir / "zh_data.bin").write_bytes(head + body)

    print(f"keys matched           : {len(common)}")
    print(f"unique english texts   : {len(eng_to_zh)}")
    print(f"glyph slots            : {need} placed in ink-free retail blocks at {CELL}px")
    print(f"blob bytes             : {len(blob)}")
    print(f"zh_data.bin            : {(args.out_dir/'zh_data.bin').stat().st_size} bytes")
    print("OK - Chinese pack generated from local Xbox 360 inputs")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
