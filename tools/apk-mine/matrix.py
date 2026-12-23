#!/usr/bin/env python3
"""Feature table for docs/FEATURES.md: which of the mined apps mention a feature, and its state in OSS Focus.

Usage: matrix.py features.json Name=facts.json [Name=facts.json ...]

facts.json is the output of mine.py --aapt2. A feature counts as present when the app's own texts match the
feature's pattern, so a dash means "not mentioned in this build", not "the phone cannot do it".
"""
import json
import re
import sys


def main():
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    features = json.load(open(sys.argv[1]))
    apps = []
    for arg in sys.argv[2:]:
        name, path = arg.split("=", 1)
        texts = json.load(open(path))["strings"].values()
        apps.append((name, " \n ".join(str(t) for t in texts).lower()))
    group = None
    for g, name, pattern, state, note in features:
        if g != group:
            group = g
            print("\n### %s\n" % g)
            print("| Feature | " + " | ".join(a[0] for a in apps) + " | OSS Focus | Note |")
            print("|---|" + ":-:|" * len(apps) + "---|---|")
        rx = re.compile(pattern)
        marks = ["yes" if rx.search(text) else "–" for _, text in apps]
        print("| %s | %s | %s | %s |" % (name, " | ".join(marks), state[0].upper() + state[1:], note))


if __name__ == "__main__":
    main()
