#!/usr/bin/env bash
# Pobiera upstream llama.cpp (silnik asystenta) w wersji z native/versions.env
# do native/assistant-src/ i nakłada patche z native/patches/assistant/.
# Osobne od fetch-sources.sh: źródła silnika ACE-Step i jego ggml są nietknięte.
set -euo pipefail
cd "$(dirname "$0")/.."
source native/versions.env
SRC="$PWD/native/assistant-src"
if [ "$(git -C "$SRC" rev-parse HEAD 2>/dev/null || true)" != "$ASSISTANT_REF" ]; then
  rm -rf "$SRC"; git init -q "$SRC"
  git -C "$SRC" fetch -q --depth 1 "$ASSISTANT_REPO" "$ASSISTANT_REF"
  git -C "$SRC" checkout -q FETCH_HEAD
fi
# Poprawki asystenta; checkout -f pozwala uruchomić skrypt ponownie na tym samym drzewie.
git -C "$SRC" checkout -qf HEAD
for p in native/patches/assistant/*.patch; do git -C "$SRC" apply --verbose "$PWD/$p"; done
