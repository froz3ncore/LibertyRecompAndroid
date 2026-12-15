/* Local, offline packer for the five verified menu glyphs. Link against the
 * SDK's patched libmspack. No game file is needed for an English build. */
#include <stdio.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <system.h>
#include <lzx.h>

enum { kSize = 0x260000, kFrame = 32768 };
static uint8_t data[kSize];
static int remaining, written;

static int read_frame(struct mspack_file *fp, void *buf, int n) {
    if (n > remaining) n = remaining;
    int got = (int)fread(buf, 1, n, (FILE *)fp);
    remaining -= got;
    return got;
}

static int write_frame(struct mspack_file *fp, void *buf, int n) {
    (void)fp;
    if (n < 0 || n > kSize - written) return -1;
    memcpy(data + written, buf, n);
    written += n;
    return n;
}

static int decode(FILE *file) {
    uint8_t header[20];
    if (fread(header, 1, sizeof(header), file) != sizeof(header) ||
        memcmp(header, "RSC\x05", 4) || memcmp(header + 12, "\x0f\xf5\x12\xef", 4)) return 0;
    struct mspack_system sys = *mspack_default_system;
    sys.read = read_frame;
    sys.write = write_frame;
    struct lzxd_stream *s = lzxd_init(&sys, (struct mspack_file *)file,
        (struct mspack_file *)file, 17, 0, 4096, 0, 0);
    if (!s) return 0;
    s->uncompressed_block_padding = 0;
    for (int end = kFrame; end <= kSize; end += kFrame) {
        int hi = fgetc(file);
        if (hi == 255) {
            if (fgetc(file) != 128 || fgetc(file) != 0) break;
            hi = fgetc(file);
        }
        int lo = fgetc(file);
        if (hi < 0 || lo < 0 || !(remaining = hi * 256 + lo)) break;
        s->i_ptr = s->i_end = s->inbuf;
        s->bit_buffer = s->bits_left = s->input_end = 0;
        lzxd_set_output_length(s, end);
        /* Flush the final byte separately at exact LZX frame boundaries. */
        if (lzxd_decompress(s, kFrame - 1) || lzxd_decompress(s, 1) ||
            written != end || fseek(file, remaining, SEEK_CUR)) {
            lzxd_free(s);
            return 0;
        }
    }
    lzxd_free(s);
    return written == kSize && !memcmp(data + 0x1010, "M5FT", 4);
}

/* Xenos 2D tiled DXT5A, 512 blocks per row, byte-swap within 16-bit words. */
static uint8_t coverage(unsigned px, unsigned py) {
    unsigned x = px / 4, y = py / 4;
    unsigned macro = ((x >> 5) + (y >> 5) * 16) << 10;
    unsigned micro = ((x & 7) + ((y & 14) << 2)) << 3;
    unsigned off = macro + ((micro & ~15u) << 1) + (micro & 15) + ((y & 1) << 4);
    unsigned addr = ((off & ~511u) << 3) + ((y & 16) << 7) + ((off & 448) << 2)
                  + (((((y & 8) >> 2) + (x >> 3)) & 3) << 6) + (off & 63);
    const uint8_t *block = data + 0x40000 + addr;
    unsigned a = block[1], b = block[0];
    uint64_t indices = 0;
    for (unsigned i = 0; i < 6; ++i) indices |= (uint64_t)block[(i + 2) ^ 1] << (8 * i);
    unsigned c = (indices >> (3 * ((py & 3) * 4 + (px & 3)))) & 7;
    if (c < 2) return c ? b : a;
    if (a > b) return ((8 - c) * a + (c - 1) * b) / 7;
    if (c >= 6) return c == 6 ? 0 : 255;
    return ((6 - c) * a + (c - 1) * b) / 5;
}

int main(int argc, char **argv) {
    int raw = argc == 4 && strcmp(argv[1], "--raw") == 0;
    if (argc != 3 && !raw) {
        fprintf(stderr, "usage: pack_zh_menu [--raw] fonts.xtd output\n");
        return 2;
    }
    FILE *source = fopen(argv[1 + raw], "rb");
    if (!source || !decode(source)) {
        fprintf(stderr, "Unsupported font resource or LZX decode failure\n");
        return 1;
    }
    fclose(source);
    if (raw) {
        FILE *out = fopen(argv[3], "wbx");
        if (!out) { perror(argv[3]); return 1; }
        size_t n = fwrite(data, 1, sizeof(data), out);
        return fclose(out) != 0 || n != sizeof(data);
    }
    /* Centred 32x32 crops of M5FT records 1448,1842,1200,1038,810. */
    const unsigned origins[5][2] = {{224,418},{1984,514},{192,322},{1416,1136},{928,194}};
    uint8_t tiles[5 * 32 * 32];
    uint32_t hash = 2166136261u;
    for (unsigned i = 0; i < sizeof(tiles); ++i) {
        const unsigned *xy = origins[i / 1024];
        tiles[i] = coverage(xy[0] + i % 32, xy[1] + (i / 32) % 32);
        hash = (hash ^ tiles[i]) * 16777619u;
    }
    if (hash != 0x2FA6A242u) {
        fprintf(stderr, "Glyph mismatch. No output written.\n");
        return 1;
    }
    FILE *out = fopen(argv[2], "wbx");
    if (!out) { perror(argv[2]); return 1; }
    size_t n = fwrite(tiles, 1, sizeof(tiles), out);
    return fclose(out) != 0 || n != sizeof(tiles);
}
