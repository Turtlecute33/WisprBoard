#!/usr/bin/env python3
"""Compares two result folders of the typing benchmark, word by word.

Usage: compare.py <before folder> <after folder> [number of words to show, default 15]
"""
import os
import sys

before, after = sys.argv[1], sys.argv[2]
shown = int(sys.argv[3]) if len(sys.argv) > 3 else 15


def words(path):
    """Target, typed text and result for each word, or for each sentence that has no word results."""
    result = {}
    with open(path, encoding="utf-8") as lines:
        next(lines)
        for line in lines:
            f = line.rstrip("\n").split("\t")
            result[(f[0], f[1])] = (f[2], f[3], f[4])
    return result


for name in sorted(os.listdir(after)):
    if name.startswith("summary") or not name.endswith(".tsv") or not os.path.exists(os.path.join(before, name)):
        continue
    a, b = words(os.path.join(before, name)), words(os.path.join(after, name))
    # A sentence that has word results in only one folder is counted as one change.
    keys = [k for k in a if k in b]
    better = [(a[k], b[k]) for k in keys if a[k][2] != a[k][0] and b[k][2] == b[k][0]]
    worse = [(a[k], b[k]) for k in keys if a[k][2] == a[k][0] and b[k][2] != b[k][0]]
    other = sum(1 for k in keys if a[k][2] != b[k][2]) - len(better) - len(worse)
    print(f"{name[:-4]}: {len(better)} better, {len(worse)} worse, {other} different and incorrect in the two")
    for title, changes in (("better", better), ("worse", worse)):
        for old, new in changes[:shown]:
            print(f"    {title}: typed '{new[1]}' for '{new[0]}': '{old[2]}' -> '{new[2]}'")
