#!/usr/bin/env bash
# Membangun libjpeg-turbo (satu-satunya pustaka pihak ketiga) langsung dari source resminya.
set -euo pipefail
cd "$(dirname "$0")/.."
VER=3.1.0
SHA=${LIBJPEG_SHA256:-9564c72b1dfd1d6fe6274c5f95a8d989b59854575d4bbee44ade7bc17aa9bc93}
NDK=${ANDROID_NDK:?isi ANDROID_NDK dengan folder NDK}
OUT=$PWD/third_party/libjpeg-turbo/armeabi-v7a
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
curl -sSfL -o "$W/src.tgz" "https://github.com/libjpeg-turbo/libjpeg-turbo/releases/download/$VER/libjpeg-turbo-$VER.tar.gz"
echo "$SHA  $W/src.tgz" | sha256sum -c -
mkdir "$W/src"; tar xzf "$W/src.tgz" -C "$W/src" --strip-components=1
cmake -S "$W/src" -B "$W/b" -G Ninja -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=armeabi-v7a -DANDROID_ARM_NEON=ON -DANDROID_PLATFORM=android-33 -DCMAKE_BUILD_TYPE=Release \
  -DENABLE_SHARED=OFF -DWITH_JAVA=OFF -DREQUIRE_SIMD=ON -DCMAKE_INSTALL_PREFIX="$OUT" -DCMAKE_INSTALL_LIBDIR=lib
cmake --build "$W/b" --target install
cp "$W/src/LICENSE.md" "$OUT/"
