#!/usr/bin/env python3
"""Turns a fine-tune report of OSS Focus into a draft device profile.

    python3 -I tools/profile-from-report/make.py REPORT [-o app/src/main/assets/profiles/<maker>_<device>.json]

REPORT is the zip the app shares (Settings -> Fine-tune -> Share the report) or a folder it was unpacked into.
The draft holds what can be read off the report: the cameras Android does not list but that opened and
streamed, the zoom factor each stand-alone lens starts at, the sensors whose real size the camera does not
report, slow motion, what failed in the active test, and what the feature hunt found. Everything a person has
to check is said in "notes". The format is docs/PROFILES.md.

Reports come from other people's phones: the file is read as data only, run this with -I.
"""
import io
import json
import math
import re
import sys
import zipfile


def load(report):
    """probe.json, and active.json / hunt.json where the report has them."""
    out = {}
    names = ("probe.json", "active.json", "hunt.json")
    if zipfile.is_zipfile(report):
        with zipfile.ZipFile(report) as z:
            for info in z.infolist():
                base = info.filename.rsplit("/", 1)[-1]
                # 64 MB is far above any report file; a larger entry is not read.
                if base in names and info.file_size < 64 << 20:
                    out[base] = json.load(io.TextIOWrapper(z.open(info), "utf-8"))
    else:
        import os
        for n in names:
            p = os.path.join(report, n)
            if os.path.isfile(p):
                with open(p, encoding="utf-8") as f:
                    out[n] = json.load(f)
    if "probe.json" not in out:
        sys.exit("no probe.json in " + report)
    return out


def size(text):
    m = re.match(r"\s*(\d+)x(\d+)", str(text or ""))
    return (int(m.group(1)), int(m.group(2))) if m else None


def floats(text):
    return [float(x) for x in re.findall(r"\d+(?:\.\d+)?", str(text or ""))]


class Cam:
    def __init__(self, cid, c):
        ch = c.get("characteristics", {})
        self.id = cid
        self.hidden = bool(c.get("hidden"))
        self.facing = "front" if "FRONT" in str(ch.get("android.lens.facing")) else "external" if "EXTERNAL" in str(ch.get("android.lens.facing")) else "back"
        f = ch.get("android.lens.info.availableFocalLengths") or []
        self.focal = float(f[0]) if f else 0.0
        phys = floats(ch.get("android.sensor.info.physicalSize"))
        self.diag = math.hypot(phys[0], phys[1]) if len(phys) >= 2 else 0.0
        # What the lens would be on 35 mm film.
        self.eq = self.focal * 43.27 / self.diag if self.diag > 0 else 0.0
        self.array = size(ch.get("android.sensor.info.pixelArraySize"))
        self.full = size(ch.get("android.sensor.info.pixelArraySizeMaximumResolution"))
        self.caps = ch.get("android.request.availableCapabilities") or []
        self.physical = [str(x) for x in c.get("physicalCameraIds") or []]
        self.request = set(c.get("requestKeys") or [])
        out = (c.get("streams") or {}).get("output") or {}
        self.jpeg = sorted((s for s in (size(x) for x in (out.get("JPEG") or {}).get("sizes", [])) if s), key=lambda s: -s[0] * s[1])
        self.high_speed = (c.get("streams") or {}).get("highSpeedVideo") or []
        self.vendor_px = None
        # Makers say what the sensor really has in keys of their own.
        for k, v in ch.items():
            if re.search(r"(?i)(remosaic|fullsize|full_size|ultrapixel|hires|highres).*(size|dimension)", k):
                s = size(v) if isinstance(v, str) else (tuple(v[:2]) if isinstance(v, list) and len(v) >= 2 and all(isinstance(x, int) for x in v[:2]) else None)
                if s and s[0] * s[1] > (self.array[0] * self.array[1] if self.array else 0) * 1.3:
                    self.vendor_px = s

    @property
    def usable(self):
        # 0 = BACKWARD_COMPATIBLE: a camera without it gives no ordinary picture (depth, infrared).
        return 0 in self.caps


def active_ok(active, cid):
    """True / False as the active test saw the camera stream, None when it was not run on it."""
    a = (active or {}).get(cid)
    if not a:
        return None
    tests = a.get("tests") or []
    if not tests:
        return None
    return any(t.get("session") == "ok" and t.get("preview") == "ok" for t in tests)


def best_slow(c):
    best = None
    for line in c.high_speed:
        s = size(line)
        rates = [int(x) for x in re.findall(r"\[(\d+), (\d+)\]", line) for x in x]
        if not s or not rates:
            continue
        top = max(rates)
        # The highest rate counts first, then the size.
        key = (top, s[0] * s[1])
        if best is None or key > best[0]:
            best = (key, "%dx%d@%d" % (s[0], s[1], top))
    return best[1] if best else None


def make(data):
    probe = data["probe.json"]
    active = data.get("active.json")
    hunt = data.get("hunt.json")
    b = probe.get("build", {})
    cams = {cid: Cam(cid, c) for cid, c in probe.get("cameras", {}).items()}
    listed = [str(x) for x in probe.get("listedCameraIds", [])]
    hidden = [str(x) for x in probe.get("hiddenCameraIds", [])]
    notes = []
    prof = {
        "name": ("%s %s (%s)" % (b.get("manufacturer", "?"), b.get("model", "?"), b.get("device", "?"))).strip(),
        "match": {"manufacturer": re.escape(str(b.get("manufacturer", ""))).lower(), "device": re.escape(str(b.get("device", "")))},
        "tested": False,
    }

    # The lenses a listed logical camera already switches between need nothing; a hidden camera that is none of
    # those, gives ordinary pictures and has a lens of its own is one the phone's own app keeps to itself.
    behind = {p for cid in listed if cid in cams for p in cams[cid].physical}
    extra, hide = [], []
    for cid in hidden:
        c = cams.get(cid)
        if c is None:
            continue
        if not c.usable:
            hide.append(cid)
            continue
        if cid in behind:
            continue
        twin = next((o for o in listed if o in cams and cams[o].facing == c.facing and abs(cams[o].eq - c.eq) < 0.5 and set(cams[o].physical) == set(c.physical)), None)
        ok = active_ok(active, cid)
        if twin is not None:
            notes.append("Hidden camera %s has the lens and the members of camera %s: a second logical camera, left alone (try it by hand if the zoom range of %s ends early)." % (cid, twin, twin))
        elif ok is False:
            notes.append("Hidden camera %s (%.0f mm) did not stream in the active test: left out." % (cid, c.eq))
        else:
            extra.append(cid)
            notes.append("Hidden camera %s (%s, %.0f mm) is added%s." % (cid, c.facing, c.eq, "" if ok else "; the active test did not run on it, so it is unproven"))
    for cid in listed:
        if cid in cams and not cams[cid].usable:
            hide.append(cid)
    if extra:
        prof["extraCameraIds"] = extra
    if hide:
        prof["hideCameraIds"] = hide
        notes.append("Cameras %s give no ordinary picture (depth or the like): hidden." % ", ".join(hide))

    # The camera that is 1x on each side: the first listed one. Stand-alone lenses start where their focal
    # length puts them against it.
    base = {}
    for side in ("back", "front"):
        first = next((cid for cid in listed if cid in cams and cams[cid].facing == side and cams[cid].usable), None)
        if first is None:
            continue
        prof["primaryBack" if side == "back" else "primaryFront"] = first
        main = cams[first]
        for cid in [x for x in listed if x != first] + extra:
            c = cams.get(cid)
            if c and c.facing == side and c.usable and cid not in behind and main.eq > 0 and c.eq > 0:
                base[cid] = round(c.eq / main.eq, 2 if c.eq < main.eq else 1)
    if base:
        prof["lensBase"] = base

    high, sensor = {}, {}
    for cid, c in cams.items():
        if c.hidden and cid not in extra:
            continue
        if c.full and c.array and c.full[0] * c.full[1] > c.array[0] * c.array[1] * 1.3:
            high[cid] = "%dx%d" % c.full
        elif c.vendor_px:
            sensor[cid] = "%dx%d" % c.vendor_px
            notes.append("Camera %s reports %dx%d but a key of the maker says %dx%d: Hi-Res builds that size from several frames unless a recipe reaches it." % ((cid,) + c.array + c.vendor_px))
    if high:
        prof["highRes"] = high
    if sensor:
        prof["sensor"] = sensor

    for cid in listed:
        c = cams.get(cid)
        slow = best_slow(c) if c and c.facing == "back" else None
        if slow:
            prof["slowMotion"] = slow
            break

    # What the active test saw fail everywhere is switched off.
    disable = []
    if active:
        tests = [t for a in active.values() for t in (a.get("tests") or [])]
        ext = [t for t in tests if "extension" in str(t.get("name", ""))]
        if ext and all(t.get("session") != "ok" for t in ext):
            disable.append("extensions")
            notes.append("Every extension session failed in the active test: extensions are off.")
        bad = sorted({str(t.get("name")) for t in tests if t.get("session") not in ("ok", None)})
        if bad:
            notes.append("Failed in the active test: " + ", ".join(bad[:12]) + ".")
    else:
        notes.append("The report has no active test: nothing here is proven to stream.")
    if disable:
        prof["disable"] = disable

    # What the feature hunt found goes along, so that phones of this model have it without running the hunt.
    if hunt:
        found = {}
        for cid, c in (hunt.get("cameras") or {}).items():
            for t in c.get("tries") or c.get("results") or []:
                if t.get("verdict") not in ("real", "ok", "works"):
                    continue
                entry = {"recipe": t.get("recipe"), "size": t.get("size")}
                if t.get("kind") == "video-rate":
                    entry["fps"] = t.get("askedFps") or t.get("fps") or 0
                if entry["recipe"] and entry["size"]:
                    found.setdefault(cid, []).append(entry)
        if found:
            prof["found"] = found
            notes.append("Found by the feature hunt: " + "; ".join("camera %s %s" % (cid, ", ".join("%s %s" % (e["recipe"], e["size"]) + ("@%d" % e["fps"] if e.get("fps") else "") for e in v)) for cid, v in found.items()) + ".")
        else:
            notes.append("The feature hunt ran and found nothing that held.")
    else:
        notes.append("No feature hunt in the report (Fine-tune -> Run the feature hunt): the makers' ways to the full sensor and to higher frame rates are untried.")

    when = probe.get("time")
    if isinstance(when, (int, float)) and when > 0:
        import datetime
        when = datetime.datetime.fromtimestamp(when / 1000, datetime.timezone.utc).strftime("%Y-%m-%d")
    notes.append("Draft from a report of %s (Android %s, %s). Check the lens buttons against the phone's own camera app before \"tested\" is set to true." % (
        str(when or "an unknown day")[:10], b.get("release", "?"), b.get("incremental", b.get("display", "?"))))
    prof["notes"] = " ".join(notes)
    return prof


def main(argv):
    if len(argv) < 2 or argv[1] in ("-h", "--help"):
        sys.exit(__doc__)
    out = None
    if "-o" in argv:
        i = argv.index("-o")
        out = argv[i + 1]
        del argv[i:i + 2]
    prof = make(load(argv[1]))
    text = json.dumps(prof, indent=2, ensure_ascii=False) + "\n"
    if out:
        with open(out, "w", encoding="utf-8") as f:
            f.write(text)
        print("wrote " + out, file=sys.stderr)
    else:
        sys.stdout.write(text)


if __name__ == "__main__":
    main(list(sys.argv))
