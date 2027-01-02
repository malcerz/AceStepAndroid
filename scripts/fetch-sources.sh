#!/usr/bin/env bash
# Pobiera źródła silnika i ggml w wersjach z native/versions.env do native-src/.
set -euo pipefail
cd "$(dirname "$0")/.."
source native/versions.env
fetch() { # repo ref katalog
  if [ "$(git -C "$3" rev-parse HEAD 2>/dev/null || true)" = "$2" ]; then return; fi
  rm -rf "$3"; git init -q "$3"
  git -C "$3" fetch -q --depth 1 "$1" "$2"
  git -C "$3" checkout -q FETCH_HEAD
}
mkdir -p native-src
fetch "$ENGINE_REPO" "$ENGINE_REF" "$PWD/native-src/engine"
fetch "$GGML_REPO" "$GGML_REF" "$PWD/native-src/ggml-src"
# Poprawki silnika; checkout -f pozwala uruchomić skrypt ponownie.
git -C native-src/engine checkout -qf HEAD
for p in native/patches/*.patch; do git -C native-src/engine apply --verbose "$PWD/$p"; done
git -C native-src/ggml-src checkout -qf HEAD
for p in native/patches/ggml/*.patch; do git -C native-src/ggml-src apply --verbose "$PWD/$p"; done
