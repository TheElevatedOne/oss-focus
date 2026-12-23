#!/usr/bin/env python3
"""Key table of the Xiaomi camera app: every vendor key it declares, with its kind and type.

Usage: tags_xiaomi.py <decompiled-dir> <out.json> [holder.FIELD ...]

<decompiled-dir> is the output of decompile.sh for the Xiaomi camera APK. The app declares its keys in a few
holder classes as `FIELD = a(new <lambda>(n), Type.class)`, with the name returned by case n of the lambda's
switch; this script joins the two. Output: {name: {kind: request|result|characteristics, type, holder}}.
With holder fields given (as the code refers to them, e.g. la.z0.g) it prints their key names instead.
Facts only: names and types, no code.
"""
import glob, json, os, re, sys
if len(sys.argv) < 3:
    sys.exit(__doc__)
RAW, OUT = sys.argv[1:3]
index = {}
for p in glob.glob(os.path.join(RAW, "classes*", "sources", "**", "*.java"), recursive=True):
    rel = p.split("/sources/", 1)[1][:-5].replace("/", ".")
    index.setdefault(rel, p)
def read(p): return open(p, encoding="utf-8", errors="replace").read()
names_cache = {}
def names_of(cls):
    if cls in names_cache: return names_cache[cls]
    out = {}
    p = index.get(cls)
    if p:
        cur = None
        for line in read(p).splitlines():
            m = re.match(r"\s*case (\d+):", line)
            if m: cur = int(m.group(1)); continue
            if re.match(r"\s*default:", line): cur = "default"; continue
            m = re.match(r'\s*return "([^"]+)";', line)
            if m and cur is not None:
                out.setdefault(cur, m.group(1)); cur = None
    names_cache[cls] = out
    return out
tags, declared, unresolved = {}, 0, 0
for cls, p in index.items():
    if not cls.startswith("la."): continue
    text = read(p)
    kinds = set(re.findall(r"E0<(CaptureRequest|CameraCharacteristics|CaptureResult)\.Key<", text))
    if not kinds: continue
    imports = dict((m.group(2), m.group(1)) for m in re.finditer(r"^import ([\w.]+)\.(\w+);", text, re.M))
    field_kind = dict((m.group(2), m.group(1)) for m in re.finditer(r"E0<(CaptureRequest|CameraCharacteristics|CaptureResult)\.Key<[^;=]*?>>\s+(\w+)\b", text))
    consts = {}
    for line in text.splitlines():
        m = re.search(r"\bint (\w+) = (\d+);", line)
        if m: consts[m.group(1)] = int(m.group(2))
        m = re.search(r"(\w+) = a\(new (\w+)\((\w+)\), ([\w\[\].]+)\.class\)", line)
        if not m: continue
        field, lam, idx, typ = m.groups()
        declared += 1
        n = int(idx) if idx.isdigit() else consts.get(idx)
        full = imports.get(lam, "la") + "." + lam
        nm = names_of(full)
        name = nm.get(n) if n is not None else None
        if name is None and "default" in nm and n is not None and n not in nm: name = nm["default"]
        if name is None: unresolved += 1; continue
        kind = field_kind.get(field) or (list(kinds)[0] if len(kinds) == 1 else "?")
        tags[name] = {"kind": {"CaptureRequest": "request", "CameraCharacteristics": "characteristics", "CaptureResult": "result"}.get(kind, kind), "type": typ, "holder": cls + "." + field}
json.dump(dict(sorted(tags.items())), open(OUT, "w"), indent=1)
print(declared, "declared,", len(tags), "resolved,", unresolved, "unresolved")
for want in sys.argv[3:]:
    for name, v in tags.items():
        if v["holder"] == want:
            print(want, name, v["kind"], v["type"])
