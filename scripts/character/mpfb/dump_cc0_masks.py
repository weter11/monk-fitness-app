#!/usr/bin/env python3
"""Dump MPFB2's CC0 region masks to an npz the asset builder can composite.

MPFB ships ten 2048x2048 textures that share the MakeHuman UV layout this body was generated on.
The skin ones are binary *masks* (median lit texel = 1.0), not painted detail: `mpfb_face.jpg`
marks the head island, `mpfb_lips.jpg` the lips, and so on. The builder uses them to place its own
skin tone, brow and lip colour on the texels that actually belong to the face.

    blender --background --factory-startup --python scripts/character/mpfb/dump_cc0_masks.py -- \
        --out /tmp/mpfb_masks.npz
"""

import os
import sys

import bpy
import numpy as np

MASKS = ("mpfb_face", "mpfb_lips", "mpfb_eyelids", "mpfb_ears", "mpfb_fingernails")
DATA = os.path.join(
    bpy.utils.user_resource("EXTENSIONS", path="user_default", create=False), "mpfb", "data", "textures"
)


def main():
    argv = sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else []
    out = argv[argv.index("--out") + 1] if "--out" in argv else "/tmp/mpfb_masks.npz"
    arrays = {}
    for name in MASKS:
        path = os.path.join(DATA, name + ".jpg")
        image = bpy.data.images.load(path)
        width, height = image.size
        pixels = np.array(image.pixels[:], dtype=np.float32).reshape(height, width, 4)
        # Blender's pixel rows run bottom-up; the GLB's TEXCOORD_0 origin is the image's top-left.
        mask = (pixels[::-1, :, :3].mean(axis=2) > 0.5).astype(np.uint8)
        arrays[name] = mask
        print("MASK %s %dx%d lit=%d" % (name, width, height, int(mask.sum())))
    np.savez_compressed(out, **arrays)
    print("WROTE " + out)


main()
