#!/bin/zsh
# Typing accuracy benchmark. README.md in this folder gives the method.
# Usage: run.zsh [name]   The results go to app/build/typing-bench/<name> (default: result).
# Environment: TYPING_BENCH_LIMIT (sentences for each language), TYPING_BENCH_SIGMA (tap noise),
# TYPING_BENCH_ONLY (regular expression for the scenario names), TYPING_BENCH_PROBE (see README.md).
# TYPING_BENCH_DICTS (folder with main_it.dict or main_en-US.dict to test in place of the APK dictionaries).
set -euo pipefail

root=${0:A:h:h:h}
build=$root/app/build/typing-bench
jni=$root/app/src/main/jni
: ${JAVA_HOME:=/opt/homebrew/opt/openjdk@21}
jni_h=($JAVA_HOME/**/jni.h(N[1])) jni_md_h=($JAVA_HOME/**/jni_md.h(N[1]))
[[ -n $jni_h && -n $jni_md_h ]] || { print -u2 "no jni.h below $JAVA_HOME"; exit 1 }
[[ $OSTYPE == darwin* ]] && lib=$build/libjni_latinime.dylib || lib=$build/libjni_latinime.so
mkdir -p $build

# The native dictionary code for this machine. With it, the test needs no device.
clang++ -std=c++17 -O2 -shared -fPIC -DHOST_TOOL -w -I $jni/src -I $jni -I ${jni_h:h} -I ${jni_md_h:h} \
    -o $lib $jni/*.cpp $jni/src/**/*.cpp

cd $root
export JAVA_HOME TYPING_BENCH_LIB=$lib TYPING_BENCH_OUT=$build/${1:-result}
export TYPING_BENCH_CORPUS=${TYPING_BENCH_CORPUS:-$root/tools/typing-bench/corpus}
./gradlew -q :app:testDebugNoMinifyUnitTest --tests '*TypingBenchmark' --rerun --no-daemon --no-parallel
if [[ -n ${TYPING_BENCH_PROBE:-} ]]; then cat $TYPING_BENCH_OUT/probe.txt; else column -t -s $'\t' $TYPING_BENCH_OUT/summary.tsv; fi
