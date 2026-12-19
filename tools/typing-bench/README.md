# Typing benchmark

This tool measures how well the keyboard corrects typed text. It types test sentences into a fake
text field and compares the text in the field with the sentence. Use it before and after each
change to a dictionary, to the correction rules or to the autocorrect threshold.

## Run

```zsh
tools/typing-bench/run.zsh               # all scenarios, about 20 minutes (estimate)
tools/typing-bench/run.zsh after-change  # results in app/build/typing-bench/after-change
TYPING_BENCH_ONLY='it\+en' TYPING_BENCH_LIMIT=200 tools/typing-bench/run.zsh quick
TYPING_BENCH_PROBE='it,en-US|Oggi vado |ko ny' tools/typing-bench/run.zsh   # suggestions for single words
TYPING_BENCH_DICTS=~/new-dicts tools/typing-bench/run.zsh new-dicts   # test main_it.dict or main_en-US.dict from a folder
tools/typing-bench/compare.py app/build/typing-bench/{result,after-change}   # the words that changed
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
language, then five of the other). Each one has five typists:

| Typist | Taps |
| --- | --- |
| clean | The centre of each key. Accents and apostrophes come from the popup keys. |
| lazy | The centre of each key, but no accent and no apostrophe ("perche", "dont"). |
| lowercase | The centre of each key, but no shift key ("roma", "i"). Only the automatic shift gives a capital letter. |
| noisy | A normal distribution around the key centre. The standard deviation is 0.22 of the key width (`TYPING_BENCH_SIGMA`). A tap on a function key is done again. |
| sloppy | As noisy. In addition, 0.8 % of the taps are missed (letters and spaces), 0.4 % are done twice, and 0.15 % of the letter pairs are swapped. |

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
| misaligned | Words of sentences where the number of words changed (an error on the space bar, or a word that the keyboard split). |
| wrong, right word in strip % | Part of the errors where the correct word was one of the 3 suggestions. |
| next word predicted % | Part of the words that were one of the 3 suggestions before their first letter. |
| letters saved % | Part of the letters that a tap on a suggestion can save (clean typist only). |
| ms per word | Time on the computer. Use it only to compare two runs on the same computer. |

## Baseline

Release 7.19.1, 2026-12-19. Each number is for this corpus and this tap model only.
Record the numbers of each release that changes correction here.

| Scenario | Language | Words | Error % | Harmed | Fixed | Not fixed | Wrong fix | Misaligned | Next word predicted % | Letters saved % |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| it-clean | it | 11533 | 0.67 | 37 | 0 | 0 | 0 | 101 | 6.26 | 26.64 |
| it-lazy | it | 11533 | 4.69 | 32 | 416 | 447 | 9 | 119 | 5.99 | - |
| it-lowercase | it | 11533 | 1.39 | 29 | 125 | 83 | 8 | 101 | 6.26 | - |
| it-noisy | it | 11533 | 2.09 | 23 | 959 | 131 | 38 | 134 | 6.21 | - |
| it-sloppy | it | 11533 | 6.21 | 53 | 1282 | 361 | 108 | 612 | 6.19 | - |
| en-clean | en | 13515 | 0.21 | 25 | 0 | 0 | 0 | 13 | 15.89 | 28.56 |
| en-lazy | en | 13515 | 0.79 | 23 | 578 | 77 | 1 | 25 | 15.81 | - |
| en-lowercase | en | 13515 | 0.84 | 18 | 345 | 82 | 8 | 13 | 15.89 | - |
| en-noisy | en | 13515 | 1.51 | 17 | 1030 | 101 | 33 | 183 | 15.78 | - |
| en-sloppy | en | 13515 | 4.88 | 51 | 1497 | 319 | 143 | 519 | 15.13 | - |
| it+en-clean | it | 11533 | 0.49 | 21 | 0 | 0 | 0 | 94 | 6.23 | 25.99 |
| it+en-clean | en | 13515 | 0.21 | 24 | 0 | 0 | 0 | 13 | 15.30 | 26.03 |
| it+en-lazy | it | 11533 | 4.51 | 16 | 416 | 447 | 9 | 112 | 5.95 | - |
| it+en-lazy | en | 13515 | 0.83 | 22 | 572 | 83 | 1 | 25 | 15.20 | - |
| it+en-lowercase | it | 11533 | 1.13 | 19 | 140 | 74 | 2 | 94 | 6.24 | - |
| it+en-lowercase | en | 13515 | 0.91 | 18 | 335 | 92 | 8 | 13 | 15.30 | - |
| it+en-noisy | it | 11533 | 2.25 | 12 | 923 | 157 | 42 | 142 | 6.15 | - |
| it+en-noisy | en | 13515 | 1.65 | 15 | 1009 | 121 | 34 | 183 | 15.19 | - |
| it+en-sloppy | it | 11533 | 6.52 | 43 | 1221 | 383 | 123 | 631 | 6.13 | - |
| it+en-sloppy | en | 13515 | 5.28 | 51 | 1445 | 348 | 136 | 588 | 14.55 | - |

History of the error rates (it-noisy, en-noisy, it+en-noisy it and en):

| Release | Change | it | en | it+en it | it+en en |
| --- | --- | ---: | ---: | ---: | ---: |
| 7.18.0 | first measure | 2.11 | 1.95 | 2.84 | 2.01 |
| 7.18.1 | frequency rules for tap errors | 2.09 | 1.90 | 2.38 | 1.94 |
| 7.19.1 | AOSP English dictionary again | 2.09 | 1.51 | 2.25 | 1.65 |
| 7.20.0 | emoji dictionaries in the APK | 2.09 | 1.51 | 2.25 | 1.65 |

The emoji dictionaries make a lookup about two times as long on the computer (4 to 8 ms for each
word, an estimate), and change no result. Before 7.20.0 an emoji as the first suggestion put the
second best word in front of the best one ("dont" became "font").

The English dictionary of 6.8.0 to 7.19.0 (279k words, 105k next-word pairs) was worse than the
AOSP one (161k words, 482k pairs) for each typist with errors, and predicted the next word half as
frequently (8.5 % against 15.9 %). The AOSP list is from 2014 and does not have newer words.

## Limits

- The taps are a model, not data from persons. The noise has no offset and is the same for each
  key. Use the results to compare two versions of the keyboard, not as an absolute error rate.
- No glide typing and no manual corrections. The rates of the slips are estimates.
- A fast typist can tap before the suggestions are ready. The benchmark does not show that.
- The sentences are short and simple. They are not chat text with slang, names or emoji.

## Corpus

`corpus/it.tsv` and `corpus/en.tsv` have 2000 sentences each from [Tatoeba](https://tatoeba.org)
(CC BY 2.0 FR). The columns are the sentence id, the contributor and the text. `make-corpus.py`
made them from the exports of 2026-12-18. Do not make a dictionary from these sentences: the test
data must stay independent.
