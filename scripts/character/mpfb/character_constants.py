#!/usr/bin/env python3
"""Read the shared character material/pose config so every generator states one value.

The JSON beside this file is the source of truth. Import the constants, not the file path: a
generator called from any working directory resolves the config relative to this module.
"""
import json
import os

CONFIG_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "character_materials.json")

with open(CONFIG_PATH) as _fh:
    CONFIG = json.load(_fh)

MATERIALS = CONFIG["materials"]

SKIN = {
    "baseColor": list(MATERIALS["skin"]["baseColor"]),
    "metallic": MATERIALS["skin"]["metallic"],
    "roughness": MATERIALS["skin"]["roughness"],
}
APPAREL = {
    "baseColor": list(MATERIALS["apparel"]["baseColor"]),
    "metallic": MATERIALS["apparel"]["metallic"],
    "roughness": MATERIALS["apparel"]["roughness"],
}
SHEEN = {
    "color": list(MATERIALS["sheen"]["color"]),
    "roughness": MATERIALS["sheen"]["roughness"],
}
EYE = {
    "metallic": MATERIALS["eye"]["metallic"],
    "baseColor": list(MATERIALS["eye"]["baseColor"]),
    "roughness": MATERIALS["eye"]["roughness"],
}
CORNEA = {
    "metallic": MATERIALS["cornea"]["metallic"],
    "baseColor": list(MATERIALS["cornea"]["baseColor"]),
    "roughness": MATERIALS["cornea"]["roughness"],
    "clearcoat": MATERIALS["cornea"]["clearcoat"],
}
HAIR = {
    "metallic": MATERIALS["hair"]["metallic"],
    "baseColor": list(MATERIALS["hair"]["baseColor"]),
    "roughness": MATERIALS["hair"]["roughness"],
}

SKIN_ROUGHNESS = SKIN["roughness"]
APPAREL_METALLIC = APPAREL["metallic"]
APPAREL_ROUGHNESS = APPAREL["roughness"]
SHEEN_ROUGHNESS = SHEEN["roughness"]

STANDING_ABDUCTION_DEGREES = CONFIG["pose"]["standing_abduction_degrees"]
TOE_OUT_DEGREES = CONFIG["pose"]["toe_out_degrees"]
ARM_ABDUCTION_DEGREES = CONFIG["bind"]["arm_abduction_degrees"]
