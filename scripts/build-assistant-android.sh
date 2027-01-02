#!/usr/bin/env bash
# Buduje biblioteki asystenta (llama.cpp + ggml-hexagon + most JNI) dla telefonu
# i kopiuje je do app/src/main/jniLibs/arm64-v8a, obok bibliotek silnika ACE-Step.
#
# Obraz: ghcr.io/snapdragon-toolchain/arm64-android:v0.8 (digest z
# ggml/src/ggml-hexagon/toolchain.json w przypiętym llama.cpp). Obraz v0.7
# używany przez silnik ACE-Step NIE wystarcza: backend Hexagon z tego pinu
# waliduje toolchain względem manifestu (Hexagon SDK 6.7.0.0, Tools 21.0.04,
# NDK r29) i przerywa konfigurację CMake przy starszym SDK/NDK. Dlatego tylko
# asystent buduje się w v0.8, a silnik zostaje na v0.7.
#
# Kolejność lokalnie: najpierw scripts/build-native-android.sh (kasuje cały
# jniLibs), potem ten skrypt (dokłada tylko własne biblioteki).
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ANDROID_NDK_ROOT:?}" "${HEXAGON_SDK_ROOT:?}" "${HEXAGON_TOOLS_ROOT:?}"
[ -f native/assistant-src/include/llama.h ] || scripts/fetch-assistant-sources.sh
OUT=$PWD/native/assistant-out LIBS=$PWD/app/src/main/jniLibs/arm64-v8a
ARCH="-march=armv8.7a+fp16+dotprod+i8mm"
# Flagi jak w presecie arm64-android-snapdragon z docs/backend/snapdragon upstreamu,
# bez -flto (linkowanie LTO całego llama.cpp jest wolne, a zysk dla spike'a nieznany).
FLAGS="$ARCH -fvectorize -ffp-model=fast -fno-finite-math-only -D_GNU_SOURCE"

cmake -S native/assistant -B "$OUT/build" -G Ninja -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-31 \
  -DCMAKE_C_FLAGS="$FLAGS" -DCMAKE_CXX_FLAGS="$FLAGS" \
  -DHEXAGON_SDK_ROOT="$HEXAGON_SDK_ROOT" -DHEXAGON_TOOLS_ROOT="$HEXAGON_TOOLS_ROOT" \
  -DPREBUILT_LIB_DIR=android_aarch64 \
  -DCMAKE_INSTALL_PREFIX="$OUT/install"
cmake --build "$OUT/build"
cmake --install "$OUT/build"

# Tylko biblioteki asystenta; bibliotek silnika ACE-Step nie ruszamy.
# Nazwy z prefiksem assistant- i skel libggml-htp-llm-v81.so pochodzą z patchy
# w native/patches/assistant/ i nie kolidują z libqvac-speech-ggml*/libggml-htp-v81.so.
mkdir -p "$LIBS"
for f in assistant_jni assistant-llama assistant-ggml assistant-ggml-base \
         assistant-ggml-cpu assistant-ggml-hexagon ggml-htp-llm-v81; do
  src=$(find "$OUT/install" -name "lib$f.so" -print -quit)
  [ -n "$src" ] || { echo "Brak lib$f.so w $OUT/install" >&2; find "$OUT/install" -name '*.so' >&2; exit 1; }
  cp -L "$src" "$LIBS/lib$f.so"
done
ls -l "$LIBS"
for f in assistant_jni assistant-llama assistant-ggml assistant-ggml-base \
         assistant-ggml-cpu assistant-ggml-hexagon ggml-htp-llm-v81; do
  test -s "$LIBS/lib$f.so" || { echo "Brak lib$f.so" >&2; exit 1; }
done
