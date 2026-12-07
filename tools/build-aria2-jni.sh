#!/usr/bin/env bash
set -euo pipefail
# Usage: build-aria2-jni.sh /path/to/aria2-next-3.1.3 /external/build/dir /path/to/ndk
source_dir=$(realpath "${1:?aria2-next source directory required}")
mkdir -p "${2:?external build directory required}"
build_dir=$(realpath "$2")
export TMPDIR="$build_dir/tmp"
mkdir -p "$TMPDIR"
ndk=$(realpath "${3:?Android NDK required}")
bridge=$(cd "$(dirname "$0")/../app/src/main/cpp" && pwd)
api=26
export PATH="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH"
export CC="aarch64-linux-android${api}-clang" CXX="aarch64-linux-android${api}-clang++"
export CMAKE_BUILD_PARALLEL_LEVEL=2
flags=(-G Ninja -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake"
  -DANDROID_ABI=arm64-v8a
  -DANDROID_PLATFORM=android-$api -DANDROID_STL=c++_static
  -DCMAKE_BUILD_TYPE=Release -DARIA2_BUILD_JOBS=2 -DCMAKE_C_FLAGS='-O2 -fPIC' -DCMAKE_CXX_FLAGS='-O2 -fPIC')
cmake -S "$source_dir" -B "$build_dir/ndk-build" "${flags[@]}"
cmake --build "$build_dir/ndk-build" --target aria2_dependencies
cmake -S "$bridge" -B "$build_dir/jni" "${flags[@]}" \
  -DARIA2_SOURCE_DIR="$source_dir" \
  -DARIA2_DEPENDENCY_ROOT="$build_dir/ndk-build/dependencies" \
  -DARIA2_BOOST_ROOT="$source_dir/third_party/boost"
cmake --build "$build_dir/jni" --target dlmen_aria2
library="$build_dir/jni/libdlmen_aria2.so"
llvm-readelf -hW "$library" | grep -E 'Machine:.*AArch64'
if llvm-readelf -lW "$library" | grep -q 'INTERP'; then
  echo 'Expected an Android shared library, not a program with an interpreter' >&2
  exit 1
fi
llvm-readelf --dyn-syms -W "$library" | grep -F 'Java_com_dlmanager_enhance_engine_Aria2Native_dispatch'
mkdir -p "$build_dir/jniLibs/arm64-v8a"
llvm-strip --strip-unneeded -o "$build_dir/jniLibs/arm64-v8a/libdlmen_aria2.so" "$library"
