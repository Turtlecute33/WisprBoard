# Typing benchmark

This tool measures how well the keyboard corrects typed text. It types test sentences into a fake
text field and compares the text in the field with the sentence. Use it before and after each
change to a dictionary, to the correction rules or to the autocorrect threshold.

## Run

```zsh
tools/typing-bench/run.zsh               # all scenarios, about 15 minutes (estimate)
tools/typing-bench/run.zsh after-change  # results in app/build/typing-bench/after-change
TYPING_BENCH_ONLY='it\+en' TYPING_BENCH_LIMIT=200 tools/typing-bench/run.zsh quick
TYPING_BENCH_PROBE='it,en-US|Oggi vado |ko ny' tools/typing-bench/run.zsh   # suggestions for single words
diff app/build/typing-bench/{result,after-change}/it+en-noisy.tsv   # the words that changed
```

Necessary: macOS or Linux, `clang++`, JDK 21. No device and no emulator.

## Method

- The script builds the native dictionary code (`app/src/main/jni`) for the computer. The test
  (`TypingBenchmark.kt`) runs the keyboard service in Robolectric with this library and with the
  dictionaries of the APK. Each tap goes through `LatinIME`, `InputLogic`, `Suggest` and the native
  code, as on a device.
- The text field is that of a messaging app (automatic capitals, autocorrect permitted). Each
  sentence starts in an empty field.
- A tap is a point on the alphabet keyboard (1080 x 664 px, QWERTY). The usual key detection finds
  the key. The keyboard gets the key and the coordinates.
- The typist is slow: the suggestions are ready before the next tap.
- Learning is off, so that a result does not depend on the sentences before it.

Scenarios: Italian, English, and Italian with English (multilingual typing, five sentences of one
language, then five of the other). Each one has four typists:

| Typist | Taps |
| --- | --- |
| clean | The centre of each key. Accents and apostrophes come from the popup keys. |
| lazy | The centre of each key, but no accent and no apostrophe ("perche", "dont"). |
| lowercase | The centre of each key, but no shift key ("roma", "i"). Only the automatic shift gives a capital letter. |
| noisy | A normal distribution around the key centre. The standard deviation is 0.22 of the key width (`TYPING_BENCH_SIGMA`). A tap on a function key is done again. |

## Results

`summary.tsv` has one line for each scenario and language. `<scenario>.tsv` has one line for each word.

| Column | Meaning |
| --- | --- |
| error % | Words in the field that are not the words of the sentence. Capital letters and punctuation count. |
| ok | Typed correctly, not changed. |
| harmed | Typed correctly, changed by the keyboard. |
| fixed | Typed incorrectly, corrected. |
| not fixed | Typed incorrectly, not changed. |
| wrong fix | Typed incorrectly, changed to a different incorrect word. |
| misaligned | Words of sentences where the number of words changed (a tap error on the space bar). |
| wrong, right word in strip % | Part of the errors where the correct word was one of the 3 suggestions. |
| next word predicted % | Part of the words that were one of the 3 suggestions before their first letter. |
| letters saved % | Part of the letters that a tap on a suggestion can save (clean typist only). |
| ms per word | Time on the computer. Use it only to compare two runs on the same computer. |

## Baseline

Release 7.18.0, 2026-12-19. Each number is for this corpus and this tap model only.

| Scenario | Language | Words | Error % | Harmed | Fixed | Not fixed | Wrong fix | Misaligned | Next word predicted % | Letters saved % |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| it-clean | it | 11533 | 0.67 | 37 | 0 | 0 | 0 | 101 | 6.26 | 26.64 |
| it-lazy | it | 11533 | 4.69 | 32 | 416 | 447 | 9 | 119 | 5.99 | - |
| it-lowercase | it | 11533 | 1.39 | 29 | 125 | 83 | 8 | 101 | 6.26 | - |
| it-noisy | it | 11533 | 2.11 | 23 | 957 | 131 | 40 | 134 | 6.21 | - |
| en-clean | en | 13515 | 0.21 | 24 | 0 | 0 | 0 | 13 | 8.51 | 23.84 |
| en-lazy | en | 13515 | 1.17 | 23 | 527 | 128 | 1 | 25 | 8.47 | - |
| en-lowercase | en | 13515 | 1.01 | 16 | 321 | 109 | 8 | 13 | 8.49 | - |
| en-noisy | en | 13515 | 1.95 | 15 | 969 | 151 | 48 | 170 | 8.41 | - |
| it+en-clean | it | 11533 | 0.47 | 21 | 0 | 0 | 0 | 86 | 6.25 | 24.47 |
| it+en-clean | en | 13515 | 0.18 | 23 | 0 | 0 | 0 | 5 | 7.91 | 22.48 |
| it+en-lazy | it | 11533 | 4.49 | 16 | 416 | 448 | 9 | 104 | 5.96 | - |
| it+en-lazy | en | 13515 | 1.19 | 22 | 521 | 134 | 1 | 17 | 7.85 | - |
| it+en-lowercase | it | 11533 | 1.12 | 19 | 139 | 75 | 2 | 86 | 6.25 | - |
| it+en-lowercase | en | 13515 | 1.07 | 16 | 312 | 119 | 7 | 5 | 7.90 | - |
| it+en-noisy | it | 11533 | 2.84 | 13 | 857 | 194 | 72 | 134 | 6.12 | - |
| it+en-noisy | en | 13515 | 2.01 | 15 | 962 | 155 | 51 | 170 | 7.84 | - |

## Limits

- The taps are a model, not data from persons. The noise has no offset and is the same for each
  key. Use the results to compare two versions of the keyboard, not as an absolute error rate.
- No glide typing, no deleted or added letters, no manual corrections.
- A fast typist can tap before the suggestions are ready. The benchmark does not show that.
- The sentences are short and simple. They are not chat text with slang, names or emoji.

## Corpus

`corpus/it.tsv` and `corpus/en.tsv` have 2000 sentences each from [Tatoeba](https://tatoeba.org)
(CC BY 2.0 FR). The columns are the sentence id, the contributor and the text. `make-corpus.py`
made them from the exports of 2026-12-18. Do not make a dictionary from these sentences: the test
data must stay independent.
