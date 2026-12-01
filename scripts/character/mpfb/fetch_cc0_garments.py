#!/usr/bin/env python3
"""Fetch the CC0 garments the appearance generator dresses the bodies in.

Both assets come from the MakeHuman Community asset repository and are CC0 (their `.mhclo` header
says so as well as the repository index); the sha256 below pins the bytes so a regenerated appearance
GLB can be traced to the exact cloth it was cut from.

    python3 scripts/character/mpfb/fetch_cc0_garments.py [--root scripts/character/mpfb/cc0]

The files land in `<root>/<asset>/` with the names the `.mhclo` refers to internally — MPFB resolves
`obj_file` and `material` relative to the `.mhclo`, so renaming those breaks the load.

Licence notes:
  * sportsbra01 — "Sports Bra" by Slayer227, CC0 (repository nid 3006). Header: `license: CC0`.
  * jeanshorts  — "Jean Shorts" by Cortu, CC0 (repository nid 2800). Header: `Cortu Johnstone - CC0`.

Rejected: "Jammers Swimsuit 3" (nid 768) has the right athletic cut and the repository lists it as
CC0, but its own `.mhclo` header reads `license AGPL3`, so the two records disagree and it is not
used here.
"""

import argparse
import hashlib
import os
import sys
import urllib.request

BASE = "http://files.makehumancommunity.org/sites/default/files/clothes"

ASSETS = {
    "sportsbra01": {
        "name": "Sports Bra",
        "author": "Slayer227",
        "license": "CC0",
        "nid": 3006,
        "files": {
            "sportsbra01.mhclo": (f"{BASE}/7088/1235536589/Light_Sports_Bra.mhclo",
                                  "0bd5971ead92ed600ffb9f4e22000d7abd0fb0ed888da256bbced8df5f6ba327"),
            "Light_Sports_Bra.obj": (f"{BASE}/7088/872985246/Light_Sports_Bra.obj",
                                     "4491e916008f69b30d02bd515779025367449b93b7b31fabfa7be6d7e36d836a"),
            "Light_Sports_Bra.mhmat": (f"{BASE}/7088/122036978/Light_Sports_Bra.mhmat",
                                       "843aa4cd510afd9227d6dc08d6396b150a22924908b4fb7618fbb9915a9abbdb"),
        },
    },
    "jeanshorts": {
        "name": "Jean Shorts",
        "author": "Cortu",
        "license": "CC0",
        "nid": 2800,
        "files": {
            "jeanshorts.mhclo": (f"{BASE}/4298/1882157200/jean_shorts.mhclo",
                                 "f26d763703d6730789df5b9818e4871665928d502b4f68762c8aa96fd3779fab"),
            "jean_shorts.obj": (f"{BASE}/4298/2040908959/jean_shorts.obj",
                                "b541561dbe3eef586b643a1e38e15c5bbabce0f46ed7d1f75326b9cfcfd467a1"),
            "jean_shorts.mhmat": (f"{BASE}/4298/1380090262/jean_shorts.mhmat",
                                  "91234aad335549161f166b4c9fae8322d6896469efcbf8c64d84ffd56747675c"),
            "jean_shorts_diff.png": (f"{BASE}/4298/389029978/jean_shorts_diff.png",
                                     "36c3c78d65b2b044975bce458fdd93d203e5aaf8a48b890370c02ae8321051c7"),
            "jean_shorts_norm.png": (f"{BASE}/4298/385857608/jean_shorts_norm.png",
                                     "3fb964ed5ad1313a074650ce7957085a6fcde1d8339c86f21e2874c345356c13"),
        },
    },
}


def digest(path):
    sha = hashlib.sha256()
    with open(path, "rb") as fh:
        for block in iter(lambda: fh.read(1 << 20), b""):
            sha.update(block)
    return sha.hexdigest()


def fetch(url, path):
    with urllib.request.urlopen(url, timeout=120) as response, open(path, "wb") as fh:
        fh.write(response.read())


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=os.path.join(here, "cc0"))
    args = ap.parse_args()

    for asset, meta in ASSETS.items():
        target = os.path.join(args.root, asset)
        os.makedirs(target, exist_ok=True)
        for filename, (url, expected) in meta["files"].items():
            path = os.path.join(target, filename)
            if os.path.exists(path) and digest(path) == expected:
                state = "cached"
            else:
                fetch(url, path)
                state = "fetched"
            actual = digest(path)
            if actual != expected:
                sys.exit("%s: sha256 %s, expected %s" % (path, actual, expected))
            print("%-8s %-24s %s" % (state, filename, expected[:16]))
        print("%s — %s by %s, %s (nid %d)" % (asset, meta["name"], meta["author"],
                                              meta["license"], meta["nid"]))


if __name__ == "__main__":
    main()
