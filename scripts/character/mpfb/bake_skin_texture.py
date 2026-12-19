#!/usr/bin/env python3
"""Bake a MakeHuman atlas diffuse onto the generated body's own smart-projected UV chart.

generate_body re-unwraps the body into a clean game atlas; the MakeHuman diffuse is authored
in MakeHuman's chart.  The generator keeps that chart on a second UV layer (mh_uv in the npz),
so each target texel can look up the exact source texel through the same triangle.
"""
import json
import sys

import numpy as np


def rasterise_bake(uv, mh_uv, faces, source_rgb, size=2048):
    """uv/mh_uv: (N,2) 0..1; faces: (T,3); source_rgb: HxWx3 float 0..1. Returns uint8 RGB."""
    src_h, src_w = source_rgb.shape[:2]
    out = np.zeros((size, size, 3), dtype=np.float32)
    filled = np.zeros((size, size), dtype=bool)
    mean_col = source_rgb.reshape(-1, 3).mean(axis=0)
    out[:] = mean_col
    # precompute bilinear helper
    for face in faces:
        f = np.asarray(face, dtype=np.int64)
        tu = uv[f] * size - 0.5
        mu = mh_uv[f]
        xmin = max(int(np.floor(tu[:, 0].min())) - 1, 0)
        xmax = min(int(np.ceil(tu[:, 0].max())) + 1, size - 1)
        ymin = max(int(np.floor(tu[:, 1].min())) - 1, 0)
        ymax = min(int(np.ceil(tu[:, 1].max())) + 1, size - 1)
        if xmax < xmin or ymax < ymin:
            continue
        xs = np.arange(xmin, xmax + 1, dtype=np.float32)
        ys = np.arange(ymin, ymax + 1, dtype=np.float32)
        gx, gy = np.meshgrid(xs, ys)
        x0, y0 = tu[0]
        x1, y1 = tu[1]
        x2, y2 = tu[2]
        den = (y1 - y2) * (x0 - x2) + (x2 - x1) * (y0 - y2)
        if abs(den) < 1e-9:
            continue
        w0 = ((y1 - y2) * (gx - x2) + (x2 - x1) * (gy - y2)) / den
        w1 = ((y2 - y0) * (gx - x2) + (x0 - x2) * (gy - y2)) / den
        w2 = 1.0 - w0 - w1
        inside = (w0 >= -1e-4) & (w1 >= -1e-4) & (w2 >= -1e-4)
        if not inside.any():
            continue
        sx = (w0 * mu[0, 0] + w1 * mu[1, 0] + w2 * mu[2, 0]) * (src_w - 1)
        sy = (1.0 - (w0 * mu[0, 1] + w1 * mu[1, 1] + w2 * mu[2, 1])) * (src_h - 1)
        sx = np.clip(sx, 0, src_w - 1.001)
        sy = np.clip(sy, 0, src_h - 1.001)
        ix = sx.astype(np.int32)
        iy = sy.astype(np.int32)
        fx = (sx - ix)[..., None]
        fy = (sy - iy)[..., None]
        c00 = source_rgb[iy, ix]
        c10 = source_rgb[iy, np.minimum(ix + 1, src_w - 1)]
        c01 = source_rgb[np.minimum(iy + 1, src_h - 1), ix]
        c11 = source_rgb[np.minimum(iy + 1, src_h - 1), np.minimum(ix + 1, src_w - 1)]
        col = (c00 * (1 - fx) + c10 * fx) * (1 - fy) + (c01 * (1 - fx) + c11 * fx) * fy
        ys_i, xs_i = np.nonzero(inside)
        out[ymin + ys_i, xmin + xs_i] = col[inside]
        filled[ymin + ys_i, xmin + xs_i] = True
    # bleed the painted islands into the padding so mipmaps never pull black
    for _ in range(24):
        fill = out.copy()
        cnt = np.zeros((size, size, 1), dtype=np.float32) + 0.0
        acc = np.zeros((size, size, 3), dtype=np.float32)
        for dy, dx in ((1, 0), (-1, 0), (0, 1), (0, -1)):
            shifted = np.roll(filled, (dy, dx), axis=(0, 1))
            shifted_c = np.roll(out, (dy, dx), axis=(0, 1))
            acc += shifted_c * shifted[..., None]
            cnt += shifted[..., None]
        grow = (~filled) & (cnt[..., 0] > 0)
        if not grow.any():
            break
        out[grow] = (acc[grow] / cnt[grow])
        filled |= grow
    return np.clip(out * 255.0 + 0.5, 0, 255).astype(np.uint8)


def bake_from_npz(npz_path, source_rgb, size=2048):
    data = np.load(npz_path)
    albedo = rasterise_bake(data["uv"].astype(np.float64), data["mh_uv"].astype(np.float64),
                            data["faces"].astype(np.int64), source_rgb, size=size)
    # sample check: compare baked texel at each vertex's smart UV with source at mh UV
    uv = data["uv"]; mh = data["mh_uv"]
    sh, sw = source_rgb.shape[:2]
    px = np.clip((uv * (size - 1)).astype(int), 0, size - 1)
    mx = np.clip((mh * sw).astype(int), 0, sw - 1)
    my = np.clip(((1.0 - mh[:, 1]) * sh).astype(int), 0, sh - 1)
    baked = albedo[px[:, 1], px[:, 0]].astype(np.float32) / 255.0
    src = source_rgb[my, mx[:, 0]]
    err = np.abs(baked - src).mean()
    return albedo, {"bake_mean_abs_error": round(float(err), 4),
                    "vertex_sample_n": int(len(uv))}


if __name__ == "__main__":
    from apply_body_skin import read_png_rgb, write_png_rgb
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument("--npz", required=True)
    ap.add_argument("--source", required=True)
    ap.add_argument("--out", required=True)
    a = ap.parse_args()
    src = read_png_rgb(a.source)
    albedo, stats = bake_from_npz(a.npz, src)
    write_png_rgb(a.out, albedo)
    print(json.dumps(stats))
