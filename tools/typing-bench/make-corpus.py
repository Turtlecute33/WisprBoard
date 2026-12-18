#!/usr/bin/env python3
"""Makes a test corpus for the typing benchmark from a Tatoeba export.

Usage: make-corpus.py <lang>_sentences_detailed.tsv.bz2 <it|en> <count> > corpus/<it|en>.tsv

Input: https://downloads.tatoeba.org/exports/per_language/<ita|eng>/ (CC BY 2.0 FR).
Output lines: sentence id, contributor, text. The id and the contributor are the attribution.
The sample is fixed: the same export gives the same corpus.
"""
import bz2
import random
import re
import sys

path, lang, count = sys.argv[1], sys.argv[2], int(sys.argv[3])
letters = "A-Za-zàèéìòùÈ" if lang == "it" else "A-Za-z"
# One sentence that starts with a capital letter. Only characters that the benchmark can type.
shape = re.compile(rf"[A-ZÈ][{letters}']*(?:[,]? [{letters}']+)*[.?!]")
# The collection overuses these names. With them, a small number of names decides the result.
placeholder = re.compile(r"\b(Tom|Mary|Rima|Layla|Skura|Ziri|Sami|Yanni|Baya|Fadil|Mennad|Tatoeba)\b")
shouted = re.compile(r"\b[A-Z]{2,}\b")

seen, rows = set(), []
with bz2.open(path, "rt", encoding="utf-8") as lines:
    for line in lines:
        fields = line.rstrip("\n").split("\t")
        if len(fields) < 4 or fields[3] == r"\N":
            continue
        text = fields[2].replace("’", "'")
        words = text.split(" ")
        if not 3 <= len(words) <= 12 or not shape.fullmatch(text):
            continue
        if placeholder.search(text) or shouted.search(text):
            continue
        # The collection has many variants of one sentence (tu, voi, lei). Keep one of them.
        key = frozenset(w.lower().strip(",.?!") for w in words if len(w) > 3)
        if len(key) < 2 or key in seen:
            continue
        seen.add(key)
        rows.append((fields[0], fields[3], text))

random.Random(20261218).shuffle(rows)
print(f"# Tatoeba sentences (tatoeba.org), CC BY 2.0 FR. Columns: sentence id, contributor, text.")
for row in sorted(rows[:count], key=lambda r: int(r[0])):
    print("\t".join(row))
