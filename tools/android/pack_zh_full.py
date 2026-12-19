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
import io
import struct
import sys
import zlib
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont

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

OVERLAY_MAGIC = b"ZHOV0001"
OVERLAY_ATLAS = 2048
OVERLAY_CELL = 42        # 2048//42 = 48 -> 2304 full-res glyphs per page (2 pages = 4608)
OVERLAY_INSET = 1        # 1px outer guard -> 40x40 active UV box inside 42x42 cell
OVERLAY_ACTIVE = OVERLAY_CELL - 2 * OVERLAY_INSET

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
    ap.add_argument("--dlc-gxt", type=Path, action="append", default=[],
                    help="localized DLC GXT using the same decoded fonts.xtd (repeat per episode)")
    ap.add_argument("--out-dir", type=Path, default=OUT)
    args = ap.parse_args()
    zh_gxt = args.zh_root / "text/american.gxt"
    fonts_dat = args.zh_root / "data/fonts.dat"
    xtd = args.zh_root / "textures/fonts.xtd"
    font_inputs = (args.raw,) if args.raw else (PROBE, xtd)
    for p in (zh_gxt, args.us_gxt, fonts_dat, *args.dlc_gxt, *font_inputs, *ATLASES):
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
    # Prefer actual translations first, then preserve identity (e == z) entries
    # like "Roman" / "Niko" so DrawFullLabel never falls back to fragment slicing.
    for name, h in common:
        e, z = us[name, h], zh[name, h]
        if not e or e == z or e in eng_to_zh:
            continue
        eng_to_zh[e] = z
        eng_meta[e] = (table_idx[name], h)
    for name, h in common:
        e, z = us[name, h], zh[name, h]
        if not e or e in eng_to_zh:
            continue
        eng_to_zh[e] = z
        eng_meta[e] = (table_idx[name], h)

    # --- Menu -> Display -> Advanced custom UI strings ----------------------
    frontend_zh = {
        b"Advanced": "进阶设置",
        b"Renderer (Restart)": "渲染器 (需重启)",
        b"Emulated": "模拟",
        b"Resolution": "分辨率",
        b"Aspect Ratio": "画面比例",
        b"Display Mode": "显示模式",
        b"Vertical Sync": "垂直同步",
        b"Frame Rate Limit": "帧率限制",
        b"Draw Distance": "绘制距离",
        b"Draw Distance (~a~)": "绘制距离 (~a~)",
        b"Paper White": "纸白亮度",
        b"Peak Brightness": "峰值亮度",
        b"Anti-Aliasing": "抗锯齿",
        b"Upscaler": "超分辨率",
        b"Upscaling Quality": "超分质量",
        b"Texture Filtering": "纹理过滤",
        b"Anisotropic Filtering": "各向异性过滤",
        b"Reflection Resolution": "反射分辨率",
        b"Reflection MSAA": "反射抗锯齿",
        b"Shadow Resolution": "阴影分辨率",
        b"Output Dithering": "输出抖动",
        b"Modern shaders": "现代着色器",
        b"Motion Blur": "动态模糊",
        b"Motion Controls": "体感控制",
        b"Touch Controls": "触摸控制",
        b"Edit Touch Layout": "编辑触摸布局",
        b"DualSense Features": "DualSense 特性",
        b"Skip Intro": "跳过开场",
        b"Film Grain": "胶片颗粒",
        b"Save": "保存",
        b"Back": "返回",
        b"Previous Page": "上一页",
        b"Next Page": "下一页",
        b"Automatic": "自动",
        b"Display": "显示",
        b"Windowed": "窗口",
        b"Fullscreen": "全屏",
        b"Off": "关",
        b"On": "开",
        b"Auto": "自动",
        b"Auto HDR": "自动 HDR",
        b"Mailbox (Low Latency)": "低延迟模式",
        b"MSAA 2x (Deferred)": "MSAA 2x (延迟)",
        b"MSAA 4x (Deferred)": "MSAA 4x (延迟)",
        b"Low": "低",
        b"Medium": "中",
        b"High": "高",
        b"Ultra": "极高",
        b"Native": "原生",
        b"Ultra Quality": "极高质量",
        b"Quality": "质量",
        b"Balanced": "平衡",
        b"Performance": "性能",
        b"Original": "原始",
        b"Bilinear": "双线性",
        b"Trilinear": "三线性",
        b"Full": "完整",
        b"Unlocked": "无限制",
        b"Mouse Aim": "鼠标瞄准",
        b"Hold": "按住",
        b"Toggle": "切换",
        b"Frame Generation": "帧生成",
        b"Native AA": "原生抗锯齿",
        b"Ultra Performance": "超级性能",
    }

    # --- glyph records ------------------------------------------------------
    if args.raw:
        raw_global = args.raw.read_bytes()
    else:
        import subprocess
        raw_global = subprocess.check_output([str(PROBE), str(xtd), "17"])
    assert len(raw_global) == 0x260000 and raw_global[0x1010:0x1014] == b"M5FT"

    used = text_indices(list(zh.values()))
    for path in args.dlc_gxt:
        dlc_used = text_indices(list(parse_gxt(path.read_bytes()).values()))
        print(f"DLC glyphs: {path}: {len(dlc_used)} ({len(dlc_used.keys() - used.keys())} additional)")
        for index, count in dlc_used.items():
            used[index] = used.get(index, 0) + count
    # Highest index that either the text uses or the font defines.
    highest = max(used)
    while glyph_rect(highest + 1) is not None:
        highest += 1
    base_glyph_count = highest + 1
    print(f"text glyph indices     : {len(used)} (max {max(used)})")
    print(f"font glyph records     : {base_glyph_count} indices 0..{highest}")

    missing = sorted(i for i in used if glyph_rect(i) is None)
    if set(missing) - {SEPARATOR_INDEX}:
        print(f"unexpected missing records: {missing}", file=sys.stderr)
        return 1

    # Only bake retail glyphs that are actually referenced in GXT so spare cells
    # inside permanent font1+font3 can hold all custom Advanced menu Hanzi cleanly.
    tiles: list[bytearray | None] = []
    for index in range(base_glyph_count):
        if index not in used:
            tiles.append(None)
            continue
        rect = glyph_rect(index)
        tiles.append(None if rect is None else rasterise(rect))

    extra_chars = sorted({ch for s in frontend_zh.values() for ch in s if ord(ch) >= 0x80})
    char_to_idx: dict[str, int] = {}
    simhei = ImageFont.truetype("C:/Windows/Fonts/simhei.ttf", 18)
    for ch in extra_chars:
        idx = len(tiles)
        char_to_idx[ch] = idx
        used[idx] = 1
        tmp = Image.new("L", (32, 32), 0)
        bb = ImageDraw.Draw(tmp).textbbox((0, 0), ch, font=simhei)
        w, h = bb[2] - bb[0], bb[3] - bb[1]
        ox = (INK - w) // 2 - bb[0] + (CELL - INK) // 2
        oy = (INK - h) // 2 - bb[1] + (CELL - INK) // 2
        im = Image.new("L", (CELL, CELL), 0)
        ImageDraw.Draw(im).text((ox, oy), ch, fill=255, font=simhei)
        tiles.append(bytearray(im.get_flattened_data()))

    for eng_k, zh_str in frontend_zh.items():
        if eng_k in eng_to_zh and eng_to_zh[eng_k] != eng_k:
            continue
        enc = bytearray()
        for ch in zh_str:
            if ord(ch) < 0x80:
                enc.append(ord(ch))
            else:
                gidx = char_to_idx[ch]
                enc.append(0x80 + (gidx >> 7))
                enc.append(0x80 + (gidx & 0x7F))
        eng_to_zh[eng_k] = bytes(enc)
        eng_meta.setdefault(eng_k, (0, 0))

    eng_records: list[tuple[int, int, int, int, bytes]] = []
    for e, z in sorted(eng_to_zh.items()):
        off, ln = add_blob(z)
        ti, h = eng_meta[e]
        eng_records.append((off, ln, h, ti, e))

    glyph_count = len(tiles)
    print(f"extra frontend Hanzi   : {len(extra_chars)} (total glyphs {glyph_count})")

    # --- glyph placement: only ink-free retail blocks, split by frequency ----
    pools = []
    for n in (1, 2, 3):
        blocks = free_blocks(atlas_alpha(n))
        pools.append(block_pool(blocks))
        print(f"font{n} free 128px blocks : {len(blocks)} -> {len(pools[-1])} cells at {CELL}px")
    capacity = len(pools[0]) + len(pools[2])
    need = sum(1 for t in tiles if t is not None)
    print(f"total safe cells       : {capacity} (need {need})")
    if capacity < need:
        print("not enough ink-free retail cells for every glyph", file=sys.stderr)
        return 1

    # Most used glyphs first, so the common case needs one atlas -> one bind.
    # Retail descriptor slot 0 owns font1 (atlas 0) and slot 1 owns font3 (atlas 2),
    # both permanently loaded; slot 2 owns font2 (atlas 1, fonts_streamed_1.xtd).
    # Pack strictly into permanent font1 + font3 so streamed font2 stays untouched.
    order = sorted((i for i, t in enumerate(tiles) if t is not None),
                   key=lambda i: (-used.get(i, 0), i))
    slots: list[tuple[int, int, int, int]] = [(0, 0, 255, 0)] * glyph_count
    per_atlas = [0, 0, 0]
    target_atlases = (0, 2)
    pos_idx = 0
    taken = [0, 0, 0]
    for index in order:
        while pos_idx < len(target_atlases) and taken[target_atlases[pos_idx]] >= len(pools[target_atlases[pos_idx]]):
            pos_idx += 1
        if pos_idx >= len(target_atlases):
            print("ran out of permanent atlas cells", file=sys.stderr)
            return 1
        atlas = target_atlases[pos_idx]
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

    # --- high-resolution host overlay pack (unshrunk native fonts.xtd glyphs) ---
    per_row = OVERLAY_ATLAS // OVERLAY_CELL
    per_page = per_row * per_row
    active_indices = [i for i, t in enumerate(tiles) if t is not None]
    page_count = max(1, (len(active_indices) + per_page - 1) // per_page)
    pages = [bytearray(OVERLAY_ATLAS * OVERLAY_ATLAS) for _ in range(page_count)]
    overlay_slots: list[tuple[int, int, int, int]] = [(0, 0, 255, 0)] * glyph_count
    simhei_hi = ImageFont.truetype("C:/Windows/Fonts/simhei.ttf", 34)
    idx_to_char = {v: k for k, v in char_to_idx.items()}
    for slot_order, index in enumerate(active_indices):
        page_idx = slot_order // per_page
        cell_idx = slot_order % per_page
        px = (cell_idx % per_row) * OVERLAY_CELL
        py = (cell_idx // per_row) * OVERLAY_CELL
        page_buf = pages[page_idx]
        if index < base_glyph_count:
            rect = glyph_rect(index)
            if rect is None:
                continue
            gx, gy, gw, gh, a, b, c, d = rect
            ox = (a - 2) // 4
            oy = (b - 2) // 4
            dst_x0 = px + 5 + ox
            dst_y0 = py + 3 + oy
            for dy in range(gh):
                ty = dst_y0 + dy
                if ty < py + OVERLAY_INSET or ty >= py + OVERLAY_CELL - OVERLAY_INSET:
                    continue
                row_off = ty * OVERLAY_ATLAS
                for dx in range(gw):
                    tx = dst_x0 + dx
                    if tx < px + OVERLAY_INSET or tx >= px + OVERLAY_CELL - OVERLAY_INSET:
                        continue
                    val = coverage(gx + dx, gy + dy)
                    if val > page_buf[row_off + tx]:
                        page_buf[row_off + tx] = val
        else:
            ch = idx_to_char[index]
            tmp = Image.new("L", (64, 64), 0)
            bb = ImageDraw.Draw(tmp).textbbox((0, 0), ch, font=simhei_hi)
            cw, ch_h = bb[2] - bb[0], bb[3] - bb[1]
            ox = px + (OVERLAY_CELL - cw) // 2 - bb[0]
            oy = py + (OVERLAY_CELL - ch_h) // 2 - bb[1]
            cell_im = Image.new("L", (OVERLAY_CELL, OVERLAY_CELL), 0)
            ImageDraw.Draw(cell_im).text((ox - px, oy - py), ch, fill=255, font=simhei_hi)
            cbuf = cell_im.tobytes()
            for dy in range(OVERLAY_INSET, OVERLAY_CELL - OVERLAY_INSET):
                row_off = (py + dy) * OVERLAY_ATLAS + px
                src_off = dy * OVERLAY_CELL
                page_buf[row_off + OVERLAY_INSET:row_off + OVERLAY_CELL - OVERLAY_INSET] = (
                    cbuf[src_off + OVERLAY_INSET:src_off + OVERLAY_CELL - OVERLAY_INSET]
                )
        overlay_slots[index] = (px + OVERLAY_INSET, py + OVERLAY_INSET, page_idx, 1)

    ov_head = struct.pack("<8sIIIIII", OVERLAY_MAGIC, glyph_count, OVERLAY_CELL,
                          OVERLAY_ACTIVE, page_count, OVERLAY_ATLAS, 0)
    ov_body = bytearray()
    for px, py, pg, ink_flag in overlay_slots:
        ov_body += struct.pack("<HHBB", px, py, pg, ink_flag)
    for page_buf in pages:
        png_io = io.BytesIO()
        Image.frombytes("L", (OVERLAY_ATLAS, OVERLAY_ATLAS), bytes(page_buf)).save(
            png_io, format="PNG", optimize=True)
        png_bytes = png_io.getvalue()
        ov_body += struct.pack("<I", len(png_bytes)) + png_bytes
    (args.out_dir / "zh_overlay.bin").write_bytes(ov_head + ov_body)

    print(f"keys matched           : {len(common)}")
    print(f"unique english texts   : {len(eng_to_zh)}")
    print(f"glyph slots            : {need} placed in ink-free retail blocks at {CELL}px")
    print(f"blob bytes             : {len(blob)}")
    print(f"zh_data.bin            : {(args.out_dir/'zh_data.bin').stat().st_size} bytes")
    print(f"zh_overlay.bin         : {(args.out_dir/'zh_overlay.bin').stat().st_size} bytes ({page_count}x{OVERLAY_ATLAS}px)")
    print("OK - Chinese pack generated from local Xbox 360 inputs")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
