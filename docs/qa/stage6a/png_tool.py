#!/usr/bin/env python3
"""Minimal PNG read/write for phone screenshots: decode, crop, nearest-neighbour zoom.

No PIL on this host, so this is zlib plus the five scanline filters. It handles the 8-bit
RGB/RGBA truecolour screenshots `screencap -p` produces, and writes 8-bit RGB back.
"""
import struct
import sys
import zlib


def read_png(path):
    data = open(path, "rb").read()
    assert data[:8] == b"\x89PNG\r\n\x1a\n", "not a PNG"
    pos = 8
    width = height = depth = color = None
    idat = bytearray()
    while pos < len(data):
        length = struct.unpack(">I", data[pos:pos + 4])[0]
        kind = data[pos + 4:pos + 8]
        chunk = data[pos + 8:pos + 8 + length]
        pos += 12 + length
        if kind == b"IHDR":
            width, height, depth, color = struct.unpack(">IIBB", chunk[:10])
            assert depth == 8, "only 8-bit channels are handled"
            assert color in (2, 6), "only RGB/RGBA are handled"
        elif kind == b"IDAT":
            idat += chunk
        elif kind == b"IEND":
            break
    channels = 3 if color == 2 else 4
    raw = zlib.decompress(bytes(idat))
    stride = width * channels
    out = bytearray(height * stride)
    prev = bytearray(stride)
    src = 0
    for y in range(height):
        f = raw[src]
        src += 1
        line = bytearray(raw[src:src + stride])
        src += stride
        if f == 1:
            for i in range(channels, stride):
                line[i] = (line[i] + line[i - channels]) & 0xFF
        elif f == 2:
            for i in range(stride):
                line[i] = (line[i] + prev[i]) & 0xFF
        elif f == 3:
            for i in range(stride):
                left = line[i - channels] if i >= channels else 0
                line[i] = (line[i] + ((left + prev[i]) >> 1)) & 0xFF
        elif f == 4:
            for i in range(stride):
                a = line[i - channels] if i >= channels else 0
                b = prev[i]
                c = prev[i - channels] if i >= channels else 0
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                pr = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
                line[i] = (line[i] + pr) & 0xFF
        elif f != 0:
            raise ValueError("bad filter %d" % f)
        out[y * stride:(y + 1) * stride] = line
        prev = line
    return width, height, channels, out


def write_png(path, width, height, pixels):
    """pixels: bytearray of RGB triples, row-major."""
    stride = width * 3
    raw = bytearray()
    for y in range(height):
        raw.append(0)
        raw += pixels[y * stride:(y + 1) * stride]

    def chunk(kind, payload):
        return (struct.pack(">I", len(payload)) + kind + payload +
                struct.pack(">I", zlib.crc32(kind + payload) & 0xFFFFFFFF))

    out = bytearray(b"\x89PNG\r\n\x1a\n")
    out += chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
    out += chunk(b"IDAT", zlib.compress(bytes(raw), 6))
    out += chunk(b"IEND", b"")
    open(path, "wb").write(out)


def crop_rgb(width, height, channels, pixels, x0, y0, x1, y1, zoom=1, gain=1.0):
    x0 = max(0, x0); y0 = max(0, y0); x1 = min(width, x1); y1 = min(height, y1)
    w = (x1 - x0) * zoom
    h = (y1 - y0) * zoom
    out = bytearray(w * h * 3)
    for y in range(y1 - y0):
        for x in range(x1 - x0):
            src = ((y0 + y) * width + (x0 + x)) * channels
            r = min(255, int(pixels[src] * gain))
            g = min(255, int(pixels[src + 1] * gain))
            b = min(255, int(pixels[src + 2] * gain))
            for dy in range(zoom):
                for dx in range(zoom):
                    dst = ((y * zoom + dy) * w + (x * zoom + dx)) * 3
                    out[dst] = r; out[dst + 1] = g; out[dst + 2] = b
    return w, h, out


def luma(pixels, channels, width, x, y):
    i = (y * width + x) * channels
    return (pixels[i] * 299 + pixels[i + 1] * 587 + pixels[i + 2] * 114) // 1000


if __name__ == "__main__":
    cmd = sys.argv[1]
    if cmd == "stats":
        width, height, channels, pixels = read_png(sys.argv[2])
        lums = [luma(pixels, channels, width, x, y)
                for y in range(0, height, 8) for x in range(0, width, 8)]
        lums.sort()
        print("size=%dx%d channels=%d luma min/median/p95/max=%d/%d/%d/%d" % (
            width, height, channels, lums[0], lums[len(lums) // 2],
            lums[int(len(lums) * 0.95)], lums[-1]))
    elif cmd == "crop":
        src, dst, x0, y0, x1, y1, zoom = sys.argv[2], sys.argv[3], *map(int, sys.argv[4:9])
        gain = float(sys.argv[9]) if len(sys.argv) > 9 else 1.0
        width, height, channels, pixels = read_png(src)
        w, h, out = crop_rgb(width, height, channels, pixels, x0, y0, x1, y1, zoom, gain)
        write_png(dst, w, h, out)
        print("wrote %s %dx%d" % (dst, w, h))
    elif cmd == "diff":
        a = read_png(sys.argv[2])
        b = read_png(sys.argv[3])
        x0, y0, x1, y1 = map(int, sys.argv[4:8])
        w, h, ch, pa = a
        _, _, _, pb = b
        diff = 0
        total = 0
        for y in range(y0, y1, 2):
            for x in range(x0, x1, 2):
                total += 1
                if abs(luma(pa, ch, w, x, y) - luma(pb, ch, w, x, y)) > 6:
                    diff += 1
        print("region %dx%d sampled=%d differing=%d (%.1f%%)" % (
            x1 - x0, y1 - y0, total, diff, 100.0 * diff / max(1, total)))
