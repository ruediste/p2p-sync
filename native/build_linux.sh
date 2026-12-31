#!/bin/sh
# Builds the library for the desktop application, and replaces the one in its resources.
set -e
cd "$(dirname "$0")"
build=$(mktemp -d)
trap 'rm -rf "$build"' EXIT
cmake -S . -B "$build" -DCMAKE_BUILD_TYPE=Release
cmake --build "$build" --parallel
target=../desktop/src/main/resources/native/linux-$(uname -m)
mkdir -p "$target"
strip -o "$target/libphotojpeg.so" "$build/libphotojpeg.so"
chmod 644 "$target/libphotojpeg.so"
