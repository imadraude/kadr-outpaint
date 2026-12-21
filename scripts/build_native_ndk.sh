#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BUILD_DIR="$ROOT/build-native-ndk"
JNI_OUT="$ROOT/app/src/main/jniLibs/arm64-v8a"

# Locate Android NDK
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-}}"
if [[ -z "$NDK" && -n "${ANDROID_HOME:-}" && -d "$ANDROID_HOME/ndk" ]]; then
  NDK="$(ls -d "$ANDROID_HOME/ndk/"* 2>/dev/null | sort -V | tail -n 1)"
fi
if [[ -z "$NDK" || ! -f "$NDK/build/cmake/android.toolchain.cmake" ]]; then
  echo "ERROR: Android NDK not found (ANDROID_NDK_HOME='$NDK')" >&2
  exit 1
fi
echo "=== Using NDK: $NDK ==="

# Isolated Vulkan/SPIR-V include dir (never pass raw /usr/include to NDK!)
VK_INC="$BUILD_DIR/vk-include"
rm -rf "$VK_INC"
mkdir -p "$VK_INC" "$BUILD_DIR" "$JNI_OUT"
cp -r /usr/include/vulkan "$VK_INC/"
if [[ -d /usr/include/vk_video ]]; then
  cp -r /usr/include/vk_video "$VK_INC/"
fi
cp -r /usr/include/spirv "$VK_INC/"

# Locate SPIRV-Headers CMake config
SPIRV_DIR=""
for cand in \
  /usr/share/cmake/SPIRV-Headers \
  /usr/lib/cmake/SPIRV-Headers \
  /usr/lib/x86_64-linux-gnu/cmake/SPIRV-Headers; do
  if [[ -d "$cand" ]]; then
    SPIRV_DIR="$cand"
    break
  fi
done
if [[ -z "$SPIRV_DIR" ]]; then
  echo "ERROR: SPIRV-Headers CMake package not found" >&2
  exit 1
fi
echo "=== Using SPIRV-Headers: $SPIRV_DIR ==="

GLSLC="$NDK/shader-tools/linux-x86_64/glslc"
VK_LIB="$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/31/libvulkan.so"
LIBCXX_SHARED="$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so"
LLVM_STRIP="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
LLVM_READELF="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"

for req in "$GLSLC" "$VK_LIB" "$LIBCXX_SHARED"; do
  if [[ ! -f "$req" ]]; then
    echo "ERROR: Missing required NDK file: $req" >&2
    exit 1
  fi
done

JOBS="${JOBS:-$(nproc)}"
echo "=== Configuring Kadr native engine via NDK (arm64-v8a, API 31, Vulkan + KleidiAI, jobs=$JOBS) ==="

cmake -S "$ROOT/app/src/main/cpp" -B "$BUILD_DIR" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a \
  -DANDROID_PLATFORM=android-31 \
  -DANDROID_STL=c++_shared \
  -DCMAKE_BUILD_TYPE=Release \
  -DSD_VULKAN=ON \
  -DVulkan_INCLUDE_DIR="$VK_INC" \
  -DVulkan_LIBRARY="$VK_LIB" \
  -DVulkan_GLSLC_EXECUTABLE="$GLSLC" \
  -DSPIRV-Headers_DIR="$SPIRV_DIR" \
  -DGGML_CPU_ARM_ARCH="armv9-a+fp16+dotprod+i8mm+bf16+sve+sve2" \
  -DGGML_CPU_KLEIDIAI=ON \
  -DGGML_OPENMP=OFF \
  -DGGML_NATIVE=OFF \
  -DGGML_CCACHE=OFF \
  -DCMAKE_C_FLAGS="-O3 -DNDEBUG" \
  -DCMAKE_CXX_FLAGS="-O3 -DNDEBUG"

echo "=== Building libkadr_engine.so ==="
cmake --build "$BUILD_DIR" --target kadr_engine -j "$JOBS"

echo "=== Packaging and stripping ==="
cp -f "$BUILD_DIR/libkadr_engine.so" "$JNI_OUT/libkadr_engine.so"
cp -f "$LIBCXX_SHARED" "$JNI_OUT/libc++_shared.so"
"$LLVM_STRIP" --strip-unneeded "$JNI_OUT/libkadr_engine.so"

echo "=== Verifying ELF NEEDED entries ==="
"$LLVM_READELF" -d "$JNI_OUT/libkadr_engine.so" | grep -E "NEEDED|SONAME|RUNPATH|RPATH" || true
ls -lh "$JNI_OUT"
