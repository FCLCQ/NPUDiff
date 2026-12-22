#!/usr/bin/env bash
# Build npu-terrain-service.apk: Rust JNI worker (ORT 1.29 + QNN 2.53 HTP v75) + Java foreground service.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SDK=${ANDROID_SDK:-/opt/android-sdk}
BT=$SDK/build-tools/android-15
AJAR=$SDK/platforms/android-35/android.jar
NDK=${ANDROID_NDK:-/tmp/ndk/android-ndk-r27d/toolchains/llvm/prebuilt/linux-x86_64}
OUT=/tmp/npud_build
Q=${QNN_DIR:-/tmp/qnn_probe}
export PATH="$HOME/.cargo/bin:$PATH"
export CARGO_TARGET_DIR=/tmp/npud_target
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=rust-lld
export RUSTFLAGS="-L $NDK/sysroot/usr/lib/aarch64-linux-android/21 -L $NDK/lib/clang/18/lib/linux/aarch64"
mkdir -p "$OUT/libs" "$OUT/classes" "$OUT/bin"
(cd "$HERE/rust" && cargo build --release --target aarch64-linux-android)
cp /tmp/npud_target/aarch64-linux-android/release/libnpud.so "$OUT/libs/"
cp "$Q/ort_aar/jni/arm64-v8a/libonnxruntime.so" "$OUT/libs/"
for f in libQnnHtp.so libQnnHtpV75Stub.so libQnnHtpV75Skel.so libQnnSystem.so libQnnHtpPrepare.so; do
  cp "$Q/qnn253/jni/arm64-v8a/$f" "$OUT/libs/"
done
cd "$OUT"
javac --release 8 -Xlint:-options -cp "$AJAR" -d classes "$HERE"/app/src/com/dsh/npud/*.java
java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --min-api 29 --lib "$AJAR" --output . $(find classes -name '*.class' | tr '\n' ' ')
LOADER=/usr/lib/x86_64-linux-gnu/ld-linux-x86-64.so.2
LIBPATH=/usr/lib/x86_64-linux-gnu:$BT/lib64
for t in aapt2 zipalign; do
  printf '#!/bin/sh\nexec qemu-x86_64-static -L /usr/lib/x86_64-linux-gnu %s --library-path %s %s/%s "$@"\n' "$LOADER" "$LIBPATH" "$BT" "$t" > "$OUT/bin/$t"
  chmod +x "$OUT/bin/$t"
done
"$OUT/bin/aapt2" link -o base.apk -I "$AJAR" --manifest "$HERE/app/AndroidManifest.xml" -A "$HERE/app/assets"
python3 - <<'PY'
import zipfile, os
libs = sorted(f for f in os.listdir('/tmp/npud_build/libs') if f.endswith('.so'))
with zipfile.ZipFile('/tmp/npud_build/base.apk') as zin, zipfile.ZipFile('/tmp/npud_build/unsigned.apk', 'w') as zout:
    for it in zin.infolist():
        zout.writestr(it, zin.read(it.filename))
    zout.write('/tmp/npud_build/classes.dex', 'classes.dex', compress_type=zipfile.ZIP_DEFLATED)
    for n in libs:
        zout.write('/tmp/npud_build/libs/' + n, 'lib/arm64-v8a/' + n, compress_type=zipfile.ZIP_DEFLATED)
PY
"$OUT/bin/zipalign" -f 4 unsigned.apk aligned.apk
KS="${NPUD_KEYSTORE:-$HERE/app/npud.keystore}"
[ -f "$KS" ] || /opt/toolchain/jdk-25.0.5.1+2/bin/keytool -genkeypair -keystore "$KS" -alias npud -keyalg RSA -keysize 2048 -validity 10000 -storepass android -keypass android -dname "CN=DSH NPU Terrain Service, OU=Dev, O=DSH, C=CN" >/dev/null 2>&1
java -cp "$BT/lib/apksigner.jar" com.android.apksigner.ApkSignerTool sign --ks "$KS" --ks-pass pass:android --key-pass pass:android --out "$HERE/npu-terrain-service.apk" aligned.apk 2>/dev/null
ls -lh "$HERE/npu-terrain-service.apk"
