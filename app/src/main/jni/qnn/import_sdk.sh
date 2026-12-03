#!/bin/bash
set -e
S=/root/qairt/sdk/qairt/2.50.0.260828
D=/mnt/e/Weixuan/app/src/main/jni/qnn
L=/mnt/e/Weixuan/app/src/main/jniLibs/arm64-v8a
mkdir -p "$D/include/QNN" "$L"
cp "$S"/include/QNN/*.h "$D/include/QNN/"
cp -r "$S"/include/QNN/HTP "$D/include/QNN/" 2>/dev/null || true
cp "$S"/lib/aarch64-android/libQnnHtp.so "$L"/
cp "$S"/lib/aarch64-android/libQnnHtpV81Stub.so "$L"/
cp "$S"/lib/hexagon-v81/unsigned/libQnnHtpV81Skel.so "$D"/
cp "$S"/lib/hexagon-v81/unsigned/libqnnhtpv81.cat "$D"/
ls "$D/include/QNN" | head -5
ls -l "$L"/libQnn*
ls -l "$D"/libQnnHtpV81Skel.so "$D"/libqnnhtpv81.cat
