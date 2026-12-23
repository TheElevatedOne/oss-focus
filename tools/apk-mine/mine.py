#!/usr/bin/env python3
"""Pull facts out of a camera app's APK: vendor tag names, Camera2 keys and (with aapt2) its mode and setting names.

Usage: mine.py <file.apk | file.apkm | file.xapk> [--out facts.json] [--tmp DIR] [--aapt2 PATH] [--grep REGEX]

Only names are read: the string tables of the dex files and the app's string resources. Nothing of the app is
copied into the output besides those names. The APK is opened as data and never run.
"""
import argparse
import json
import os
import re
import struct
import subprocess
import sys
import zipfile

# Name spaces that camera HALs use for vendor tags. Java packages share some of them, so the last part of a
# name has to look like a field (lower case start), not like a class.
VENDOR = (
    "xiaomi.", "com.xiaomi.", "com.mi.", "com.mediatek.", "org.codeaurora.", "org.quic.", "com.qti.", "com.qualcomm.",
    "vendor.", "samsung.android.", "com.samsung.", "com.sec.", "com.oplus.", "com.oppo.", "com.oneplus.", "com.vivo.",
    "vivo.", "com.huawei.", "com.hihonor.", "com.google.nexus.", "com.google.pixel.", "com.motorola.", "com.sony.",
    "com.sonymobile.", "com.asus.", "com.nothing.", "com.transsion.", "com.unisoc.", "com.sprd.", "com.addParameters.",
    "org.chromium.",
)
TAG = re.compile(r"^[a-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+){1,7}$")


def uleb(data, pos):
    result = shift = 0
    while True:
        b = data[pos]
        pos += 1
        result |= (b & 0x7F) << shift
        if b < 0x80:
            return result, pos
        shift += 7


def dex_strings(data):
    """Every string of one dex file."""
    if data[:4] != b"dex\n":
        return
    count, offset = struct.unpack_from("<II", data, 0x38)
    for i in range(count):
        (pos,) = struct.unpack_from("<I", data, offset + 4 * i)
        _, pos = uleb(data, pos)
        end = data.index(b"\0", pos)
        try:
            yield data[pos:end].decode("utf-8")
        except UnicodeDecodeError:
            yield data[pos:end].decode("utf-8", "replace")


def apks(path, tmp):
    """The APK itself, or the APKs inside an .apkm / .xapk bundle (unpacked one at a time)."""
    with zipfile.ZipFile(path) as z:
        inner = [n for n in z.namelist() if n.lower().endswith(".apk")]
        if not inner or any(n.startswith("classes") for n in z.namelist()):
            yield os.path.basename(path), path
            return
        for name in inner:
            out = os.path.join(tmp, os.path.basename(name))
            with z.open(name) as src, open(out, "wb") as dst:
                while True:
                    block = src.read(1 << 22)
                    if not block:
                        break
                    dst.write(block)
            yield name, out
            os.remove(out)


def resources(apk, aapt2):
    """Default-language string resources as name -> text, when aapt2 is at hand."""
    if not aapt2:
        return {}
    try:
        text = subprocess.run([aapt2, "dump", "resources", apk], capture_output=True, timeout=600).stdout.decode("utf-8", "replace")
    except (OSError, subprocess.TimeoutExpired):
        return {}
    out = {}
    name = None
    for line in text.splitlines():
        m = re.match(r"\s+resource 0x[0-9a-f]+ string/(\S+)", line)
        if m:
            name = m.group(1)
            continue
        m = re.match(r'\s+\(\) "(.*)"$', line)
        if m and name:
            out.setdefault(name, m.group(1))
            name = None
        elif re.match(r"\s+resource ", line):
            name = None
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("apk")
    ap.add_argument("--out")
    ap.add_argument("--tmp")
    ap.add_argument("--aapt2")
    ap.add_argument("--grep", help="print every dex string that matches, instead of the summary")
    a = ap.parse_args()
    # On disk next to the project (git-ignored): /tmp is RAM on many systems and a bundle holds gigabytes.
    tmp = a.tmp or os.path.join(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))), "ref", "mine", "tmp")
    os.makedirs(tmp, exist_ok=True)
    want = re.compile(a.grep) if a.grep else None
    vendor, android, hits, res = set(), set(), set(), {}
    package = version = ""
    dex_count = 0
    for name, apk in apks(a.apk, tmp):
        with zipfile.ZipFile(apk) as z:
            for entry in z.namelist():
                if not re.fullmatch(r"classes\d*\.dex", entry):
                    continue
                dex_count += 1
                for s in dex_strings(z.read(entry)):
                    if want:
                        if want.search(s):
                            hits.add(s)
                        continue
                    if len(s) > 120 or not TAG.match(s):
                        continue
                    last = s.rsplit(".", 1)[1]
                    if s.startswith("android.") and s.count(".") >= 2 and last[0].islower() and s.split(".")[1] in CAMERA2:
                        android.add(s)
                    elif s.startswith(VENDOR) and (last[0].islower() or last.isupper()):
                        vendor.add(s)
        if a.aapt2 and not want:
            res.update(resources(apk, a.aapt2))
            if not package:
                try:
                    badging = subprocess.run([a.aapt2, "dump", "badging", apk], capture_output=True, timeout=120).stdout.decode("utf-8", "replace")
                    m = re.search(r"package: name='([^']+)' versionCode='([^']*)' versionName='([^']*)'", badging)
                    if m:
                        package, version = m.group(1), m.group(3)
                except (OSError, subprocess.TimeoutExpired):
                    pass
    if want:
        for s in sorted(hits):
            print(s)
        return 0
    facts = {
        "file": os.path.basename(a.apk), "package": package, "version": version, "dexFiles": dex_count,
        "vendorTags": sorted(vendor), "camera2Keys": sorted(android), "strings": dict(sorted(res.items())),
    }
    if a.out:
        with open(a.out, "w", encoding="utf-8") as f:
            json.dump(facts, f, indent=1, ensure_ascii=False)
            f.write("\n")
    groups = {}
    for t in vendor:
        groups.setdefault(".".join(t.split(".")[:2]), []).append(t)
    print(f"{facts['file']}: {package} {version}, {dex_count} dex, {len(vendor)} vendor tag names, {len(android)} Camera2 keys, {len(res)} strings")
    for g, items in sorted(groups.items(), key=lambda kv: -len(kv[1]))[:25]:
        print(f"  {len(items):4d}  {g}.*")
    return 0


# The sections of android.hardware.camera2 metadata keys.
CAMERA2 = {
    "colorCorrection", "control", "demosaic", "edge", "flash", "hotPixel", "jpeg", "lens", "noiseReduction", "request", "scaler",
    "sensor", "shading", "statistics", "tonemap", "led", "info", "blackLevel", "sync", "reprocess", "depth", "logicalMultiCamera",
    "distortionCorrection", "heic", "automotive", "extension", "jpegr", "efv", "quirks",
}

if __name__ == "__main__":
    sys.exit(main())
