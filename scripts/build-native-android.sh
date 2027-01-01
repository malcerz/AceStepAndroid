#!/usr/bin/env bash
# Buduje biblioteki natywne dla telefonu i kopiuje je do app/src/main/jniLibs.
# Uruchamiać w obrazie ghcr.io/snapdragon-toolchain/arm64-android:v0.7
# (zawiera NDK, Hexagon SDK i OpenCL SDK).
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ANDROID_NDK_ROOT:?}" "${HEXAGON_SDK_ROOT:?}" "${HEXAGON_TOOLS_ROOT:?}" "${OPENCL_SDK_ROOT:?}"
SRC=$PWD/native-src OUT=$PWD/native-out LIBS=$PWD/app/src/main/jniLibs/arm64-v8a
ARCH="-march=armv8.7a+fp16+dotprod+i8mm"
COMMON=(-G Ninja -DCMAKE_BUILD_TYPE=Release
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake"
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-31)
GGML_FLAGS="$ARCH -fvectorize -ffp-model=fast -fno-finite-math-only -D_GNU_SOURCE"

cmake -S "$SRC/ggml-src/ggml" -B "$OUT/ggml" "${COMMON[@]}" \
  -DCMAKE_C_FLAGS="$GGML_FLAGS" -DCMAKE_CXX_FLAGS="$GGML_FLAGS" \
  -DBUILD_SHARED_LIBS=ON -DGGML_BACKEND_DL=ON -DGGML_NATIVE=OFF \
  -DGGML_OPENMP=OFF -DGGML_LLAMAFILE=OFF \
  -DGGML_HEXAGON=ON -DHEXAGON_SDK_ROOT="$HEXAGON_SDK_ROOT" -DHEXAGON_TOOLS_ROOT="$HEXAGON_TOOLS_ROOT" \
  -DPREBUILT_LIB_DIR=android_aarch64 \
  -DGGML_OPENCL=ON -DGGML_OPENCL_EMBED_KERNELS=ON \
  -DCMAKE_PREFIX_PATH="$OPENCL_SDK_ROOT" -DCMAKE_FIND_ROOT_PATH="$OPENCL_SDK_ROOT" \
  -DGGML_BUILD_TESTS=OFF -DGGML_BUILD_EXAMPLES=OFF \
  -DCMAKE_INSTALL_PREFIX="$OUT/install"
cmake --build "$OUT/ggml"
cmake --install "$OUT/ggml"

cmake -S native -B "$OUT/app" "${COMMON[@]}" \
  -DCMAKE_C_FLAGS="$ARCH" -DCMAKE_CXX_FLAGS="$ARCH" \
  -DENGINE_DIR="$SRC/engine/engines/audiogen" -DCMAKE_FIND_ROOT_PATH="$OUT/install"
cmake --build "$OUT/app"

rm -rf "$LIBS"; mkdir -p "$LIBS"
cp "$OUT/app/libacestep_jni.so" "$LIBS/"
find "$OUT/install" -name '*.so' -exec cp -L {} "$LIBS/" \;
ls -l "$LIBS"
# Bez którejkolwiek z tych bibliotek aplikacja nie ruszy na NPU.
for f in acestep_jni ggml ggml-base qvac-ggml-cpu qvac-ggml-hexagon qvac-ggml-opencl ggml-htp-v81; do
  test -s "$LIBS/lib$f.so" || { echo "Brak lib$f.so" >&2; exit 1; }
done
