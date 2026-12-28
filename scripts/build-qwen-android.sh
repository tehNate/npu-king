#!/usr/bin/env bash
# Build libcoco_qwen.so (llama.cpp v1.2.0 + libmtmd + our JNI engine) for arm64-v8a.
# Usage: ANDROID_NDK_HOME=/opt/android-sdk/ndk/28.2.13676358 scripts/build-qwen-android.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
LLAMA_TAG="${LLAMA_TAG:-v1.2.0}"
LLAMA_CPP_DIR="${LLAMA_CPP_DIR:-/tmp/opencode/llama.cpp}"
BUILD_DIR="${BUILD_DIR:-/tmp/opencode/qwen-android-build}"
NDK="${ANDROID_NDK_HOME:-/opt/android-sdk/ndk/28.2.13676358}"

if [ ! -f "$LLAMA_CPP_DIR/CMakeLists.txt" ]; then
  rm -rf "$LLAMA_CPP_DIR"
  git clone --depth 1 --branch "$LLAMA_TAG" https://github.com/ggml-org/llama.cpp.git "$LLAMA_CPP_DIR"
fi

if [ ! -f "$NDK/build/cmake/android.toolchain.cmake" ]; then
  echo "NDK not found at $NDK (set ANDROID_NDK_HOME)" >&2
  exit 1
fi

rm -rf "$BUILD_DIR"
cmake -S "$ROOT/native" -B "$BUILD_DIR" -G "Unix Makefiles" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a \
  -DANDROID_PLATFORM=android-26 \
  -DCMAKE_BUILD_TYPE=Release \
  -DLLAMA_CPP_DIR="$LLAMA_CPP_DIR"

cmake --build "$BUILD_DIR" --target coco_qwen -j"$(nproc)"

SO="$(find "$BUILD_DIR" -name 'libcoco_qwen.so' | head -1)"
if [ -z "$SO" ]; then
  echo "libcoco_qwen.so not produced" >&2
  exit 1
fi
mkdir -p "$ROOT/app/src/main/jniLibs/arm64-v8a"
cp "$SO" "$ROOT/app/src/main/jniLibs/arm64-v8a/libcoco_qwen.so"
STRIP="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
if [ -x "$STRIP" ]; then "$STRIP" --strip-unneeded "$ROOT/app/src/main/jniLibs/arm64-v8a/libcoco_qwen.so"; fi
echo "copied $SO -> $ROOT/app/src/main/jniLibs/arm64-v8a/libcoco_qwen.so"
ls -lh "$ROOT/app/src/main/jniLibs/arm64-v8a/libcoco_qwen.so"
