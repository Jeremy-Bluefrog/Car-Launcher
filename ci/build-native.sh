#!/usr/bin/env bash
# CI: build native libs from pinned upstream sources (MIT) into jniLibs.
# Requires: ANDROID_NDK_HOME, cmake, ninja, git.
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT=$PWD
NDK=${ANDROID_NDK_HOME:?ANDROID_NDK_HOME not set}
TOOLCHAIN=$NDK/build/cmake/android.toolchain.cmake
WORK=${RUNNER_TEMP:-/tmp}/car-native
mkdir -p "$WORK" app/src/main/jniLibs/arm64-v8a app/src/main/jniLibs/armeabi-v7a

WHISPER_COMMIT=c331e9ca30b539cb5104150cabd654b6d6cd011c
LLAMA_TAG=b6100

clone_pinned() { # url dir ref
  if [ ! -d "$2/.git" ]; then git clone --filter=blob:none "$1" "$2"; fi
  git -C "$2" fetch --depth 1 origin "$3" && git -C "$2" checkout -q FETCH_HEAD
}
clone_pinned https://github.com/ggml-org/whisper.cpp "$WORK/whisper.cpp" "$WHISPER_COMMIT"
clone_pinned https://github.com/ggml-org/llama.cpp "$WORK/llama.cpp" "$LLAMA_TAG"

build_abi() { # abi
  local abi=$1
  # --- whisper: static, symbols hidden, wrapper libcarwhisper.so ---
  cmake -S "$WORK/whisper.cpp" -B "$WORK/whisper-$abi" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$TOOLCHAIN" -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-29 \
    -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF \
    -DWHISPER_BUILD_TESTS=OFF -DWHISPER_BUILD_EXAMPLES=OFF -DWHISPER_BUILD_SERVER=OFF \
    -DGGML_OPENMP=OFF -DGGML_LLAMAFILE=OFF >/dev/null
  cmake --build "$WORK/whisper-$abi" -j"$(nproc)" >/dev/null
  local cxx
  cxx=$(echo "$NDK"/toolchains/llvm/prebuilt/*/bin/*-linux-android29-clang++)
  # pick compiler matching abi
  if [ "$abi" = arm64-v8a ]; then cxx=$(echo "$NDK"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android29-clang++);
  else cxx=$(echo "$NDK"/toolchains/llvm/prebuilt/*/bin/armv7a-linux-androideabi29-clang++); fi
  printf '{ global: Java_*; JNI_OnLoad; local: *; };\n' > "$WORK/exports.map"
  "$cxx" -O2 -std=c++17 -shared -fPIC \
    -I"$WORK/whisper.cpp/include" -I"$WORK/whisper.cpp/ggml/include" \
    app/src/main/cpp/carwhisper.cpp \
    -Wl,--whole-archive "$WORK/whisper-$abi/src/libwhisper.a" -Wl,--no-whole-archive \
    "$WORK/whisper-$abi/ggml/src/libggml.a" \
    "$WORK/whisper-$abi/ggml/src/libggml-cpu.a" \
    "$WORK/whisper-$abi/ggml/src/libggml-base.a" \
    -Wl,--exclude-libs,ALL -Wl,--version-script="$WORK/exports.map" \
    -llog -landroid -o "app/src/main/jniLibs/$abi/libcarwhisper.so"
  echo "built libcarwhisper.so ($abi)"
}
build_abi arm64-v8a
build_abi armeabi-v7a

# --- llama: shared libs (arm64 only, as shipped) ---
cmake -S "$WORK/llama.cpp" -B "$WORK/llama-arm64" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$TOOLCHAIN" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 \
  -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON \
  -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_TOOLS=OFF \
  -DLLAMA_BUILD_SERVER=OFF -DGGML_OPENMP=OFF -DGGML_LLAMAFILE=OFF >/dev/null
cmake --build "$WORK/llama-arm64" -j"$(nproc)" >/dev/null
find "$WORK/llama-arm64" -name 'libllama.so' -o -name 'libggml*.so' | while read -r so; do
  cp "$so" app/src/main/jniLibs/arm64-v8a/
done
CXX=$(echo "$NDK"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android29-clang++)
"$CXX" -O2 -std=c++17 -shared -fPIC \
  -I"$WORK/llama.cpp/include" -I"$WORK/llama.cpp/ggml/include" \
  app/src/main/cpp/carllm.cpp \
  -Lapp/src/main/jniLibs/arm64-v8a -lllama -lggml -lggml-base \
  -Wl,-rpath,'$ORIGIN' -llog -landroid \
  -o app/src/main/jniLibs/arm64-v8a/libcarllm.so
echo "built libcarllm.so (arm64-v8a)"

# --- libc++_shared from NDK ---
for abi in arm64-v8a armeabi-v7a; do
  src=$(find "$NDK/toolchains/llvm/prebuilt" -path "*/lib/clang/*/lib/linux/$abi/libc++_shared.so" | head -1)
  [ -n "$src" ] || src=$(find "$NDK" -name libc++_shared.so -path "*$abi*" | head -1)
  cp "$src" "app/src/main/jniLibs/$abi/libc++_shared.so"
done

# strip + report
STRIP=$(echo "$NDK"/toolchains/llvm/prebuilt/*/bin/llvm-strip)
find app/src/main/jniLibs -name '*.so' -exec "$STRIP" {} +
ls -la app/src/main/jniLibs/*/
