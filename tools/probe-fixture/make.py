#!/usr/bin/env python3
"""Reduce the probe.json of an exported report to a test fixture.

Usage: make.py <probe.json> <out.json>

Kept: the build identity, what each camera lists (characteristics, stream maps, vendor extensions, dynamic
range profiles, key names) and the video encoders. Dropped: system properties (they hold the serial numbers
of the camera modules), sensors, display.
"""
import json
import sys

BUILD = ("manufacturer", "brand", "model", "device", "product", "hardware", "sdk", "release", "socManufacturer", "socModel")
CAMERA = (
    "hidden", "characteristics", "streams", "streamsMaximumResolution", "extensions", "dynamicRangeProfiles",
    "physicalCameraIds", "camcorderProfiles", "requestKeys", "sessionKeys", "physicalRequestKeys",
)


def main() -> int:
    if len(sys.argv) != 3:
        print(__doc__, file=sys.stderr)
        return 2
    with open(sys.argv[1], encoding="utf-8") as f:
        probe = json.load(f)
    out = {
        "reportVersion": probe.get("reportVersion"),
        "build": {k: v for k, v in probe.get("build", {}).items() if k in BUILD},
        "listedCameraIds": probe.get("listedCameraIds", []),
        "hiddenCameraIds": probe.get("hiddenCameraIds", []),
        "concurrentCameraIds": probe.get("concurrentCameraIds", []),
        "cameras": {},
        "codecs": [c for c in probe.get("codecs", []) if str(c.get("type", "")).startswith("video/")],
        "lensGroups": probe.get("lensGroups"),
    }
    for cid, cam in probe.get("cameras", {}).items():
        out["cameras"][cid] = {k: cam[k] for k in CAMERA if k in cam}
    with open(sys.argv[2], "w", encoding="utf-8") as f:
        json.dump(out, f, separators=(",", ":"), ensure_ascii=False, sort_keys=True)
        f.write("\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
