#!/bin/bash
# 交叉编译 libweixuan_qnn.so（out-of-tree，产物直接落到 jniLibs）
set -e
NDK=${NDK:-/mnt/e/AndroidSDK/ndk/28.2.13676358}
CMAKE=${CMAKE:-/mnt/e/AndroidSDK/cmake/3.22.1/bin/cmake}
NINJA=${NINJA:-/mnt/e/AndroidSDK/cmake/3.22.1/bin/ninja}
SRC=/mnt/e/Weixuan/app/src/main/jni/qnn
OUT=$SRC/build
rm -rf "$OUT"
"$CMAKE" -S "$SRC" -B "$OUT" -G Ninja \
  -DCMAKE_MAKE_PROGRAM="$NINJA" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-34 \
  -DCMAKE_BUILD_TYPE=Release > /dev/null
"$CMAKE" --build "$OUT" -j 8
cp "$OUT/libweixuan_qnn.so" /mnt/e/Weixuan/app/src/main/jniLibs/arm64-v8a/
ls -l /mnt/e/Weixuan/app/src/main/jniLibs/arm64-v8a/libweixuan_qnn.so
