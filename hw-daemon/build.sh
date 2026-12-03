#!/usr/bin/env bash
set -euo pipefail

NDK=/opt/homebrew/share/android-commandlinetools/ndk/27.1.12297006
CC="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android33-clang"

cd "$(dirname "$0")"
mkdir -p build
"$CC" -O2 -Wall -Wextra -std=c11 -pthread -o build/r1-hw-daemon r1_hw_daemon.c
ls -lh build/r1-hw-daemon
file build/r1-hw-daemon
