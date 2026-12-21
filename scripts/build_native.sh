#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BUILD_DIR="$ROOT/build-native"
JNI_OUT="$ROOT/app/src/main/jniLibs/arm64-v8a"
VK_INC="$ROOT/third_party/vk-include"
SPIRV_SRC="$ROOT/third_party/vk-deps/SPIRV-Headers-main"
SPIRV_PREFIX="$ROOT/third_party/vk-deps/spirv-prefix"
GLSLC_WRAP="$ROOT/scripts/glslc_wrapper.py"
SYS_VULKAN="/system/lib64/libvulkan.so"

chmod +x "$GLSLC_WRAP"
mkdir -p "$BUILD_DIR" "$JNI_OUT"

if [[ ! -d "$SPIRV_PREFIX/share/cmake/SPIRV-Headers" ]]; then
  echo "=== Installing SPIRV-Headers locally ==="
  cmake -S "$SPIRV_SRC" -B "$ROOT/third_party/vk-deps/spirv-build" -G Ninja \
    -DCMAKE_INSTALL_PREFIX="$SPIRV_PREFIX" \
    -DSPIRV_HEADERS_ENABLE_TESTS=OFF \
    -DSPIRV_HEADERS_ENABLE_INSTALL=ON
  cmake --install "$ROOT/third_party/vk-deps/spirv-build"
fi
if [[ ! -f "$VK_INC/spirv/unified1/spirv.hpp" ]]; then
  cp -rn "$SPIRV_PREFIX/include/spirv" "$VK_INC/"
fi

# Check system Vulkan library SONAME (must be libvulkan.so, NOT libvulkan.so.1)
if [[ ! -f "$SYS_VULKAN" ]]; then
  echo "ERROR: $SYS_VULKAN not found" >&2
  exit 1
fi

JOBS="${JOBS:-$(nproc)}"
echo "=== Configuring Kadr native engine (Vulkan 1.3 + ARMv9 fp16/dotprod/i8mm/bf16/sve2 + KleidiAI, jobs=$JOBS) ==="

cmake -S "$ROOT/app/src/main/cpp" -B "$BUILD_DIR" -G Ninja \
  -DCMAKE_BUILD_TYPE=Release \
  -DSD_VULKAN=ON \
  -DVulkan_INCLUDE_DIR="$VK_INC" \
  -DVulkan_LIBRARY="$SYS_VULKAN" \
  -DVulkan_GLSLC_EXECUTABLE="$GLSLC_WRAP" \
  -DSPIRV-Headers_DIR="$SPIRV_PREFIX/share/cmake/SPIRV-Headers" \
  -DGGML_CPU_ARM_ARCH="armv9-a+fp16+dotprod+i8mm+bf16+sve+sve2" \
  -DGGML_CPU_KLEIDIAI=ON \
  -DGGML_OPENMP=OFF \
  -DGGML_NATIVE=OFF \
  -DGGML_CCACHE=OFF \
  -DCMAKE_C_FLAGS="-O3 -DNDEBUG -fPIC" \
  -DCMAKE_CXX_FLAGS="-O3 -DNDEBUG -fPIC" \
  -DCMAKE_SHARED_LINKER_FLAGS="-Wl,--no-as-needed"

echo "=== Building libkadr_engine.so ==="
cmake --build "$BUILD_DIR" --target kadr_engine -j "$JOBS"

echo "=== Packaging and stripping ==="
cp -f "$BUILD_DIR/libkadr_engine.so" "$JNI_OUT/libkadr_engine.so"
cp -f /data/data/com.termux/files/usr/lib/libc++_shared.so "$JNI_OUT/libc++_shared.so"
llvm-strip --strip-unneeded "$JNI_OUT/libkadr_engine.so" 2>/dev/null || strip --strip-unneeded "$JNI_OUT/libkadr_engine.so"
patchelf --remove-rpath "$JNI_OUT/libkadr_engine.so" 2>/dev/null || true
patchelf --remove-rpath "$JNI_OUT/libc++_shared.so" 2>/dev/null || true

echo "=== Verifying ELF NEEDED entries ==="
readelf -d "$JNI_OUT/libkadr_engine.so" | grep -E "NEEDED|SONAME|RUNPATH|RPATH" || true
ls -lh "$JNI_OUT"
