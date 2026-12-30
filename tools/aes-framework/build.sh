#!/bin/bash
# Run in the Android SDK chroot from the workspace root.
set -euo pipefail
ROOT=$PWD
APK=$(realpath "${1:?用法: bash tools/aes-framework/build.sh <对应的传送门 APK>}")
AAPT2=${AAPT2:-/opt/aapt2-arm64/aapt2}
badging=$("$AAPT2" dump badging "$APK")
version=$(sed -n "s/^package: name='io.github.peacegm365.TaplusEnhance' .*versionName='\([^']*\)'.*/\1/p" <<< "$badging")
apk_code=$(sed -n "s/^package: .*versionCode='\([0-9]*\)'.*/\1/p" <<< "$badging")
[[ $apk_code =~ ^[1-9][0-9]*$ ]] || { echo '无法读取 APK versionCode' >&2; exit 1; }
if [[ ! $version =~ ^([0-9]+)\.([0-9]+)\.([0-9]+)((Alpha|RC)([0-9]+)|fix)?$ ]]; then
    echo "无法从传送门 APK 读取有效版本：$APK" >&2
    exit 1
fi
# The add-on uses its own version code derived from the release name and channel.
major=${BASH_REMATCH[1]} minor=${BASH_REMATCH[2]} patch=${BASH_REMATCH[3]}
channel=${BASH_REMATCH[5]} serial=${BASH_REMATCH[6]:-0} suffix=${BASH_REMATCH[4]}
# A fix release follows the stable build and precedes the next patch's Alpha1.
if [[ $suffix == fix ]]; then channel=fix; fi
case $channel in Alpha) rank=0 ;; RC) rank=300 ;; fix) rank=600 ;; *) rank=599 ;; esac
version_code=$(( (major * 10000 + minor * 100 + patch) * 600 + rank + serial ))
SRC=$ROOT/tools/aes-framework
WORK=${AES_WORK:-$ROOT/_build/aes-framework-package}
OUT=$ROOT/_out/Taplus-AES-Magisk-v$version.zip
JAVA=${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-arm64}
SDK=${ANDROID_JAR:-/opt/android-sdk/platforms/android-37.0/android.jar}
D8=${D8_JAR:-/opt/android-sdk/build-tools/37.0.0/lib/d8.jar}
APKTOOL=${APKTOOL_JAR:-/tmp/apktool_2.9.3.jar}
rm -rf "$WORK/classes" "$WORK/dex"
mkdir -p "$WORK/classes" "$WORK/dex" "$ROOT/_out"
runtime=$WORK/runtime
rm -rf "$runtime"
# Apktool only needs these modules (and their transitive dependencies).
# Android shared storage cannot create symlinks for duplicate legal notices.
"$JAVA/bin/jlink" --add-modules java.desktop,java.logging --strip-debug \
    --disable-plugin dedup-legal-notices --no-header-files --no-man-pages --output "$runtime/java"
mkdir -p "$runtime/bin" "$runtime/lib/aarch64-linux-gnu"
py=$(readlink -f "$(command -v python3)")
cp "$py" "$runtime/bin/python3"
cp -L /bin/sh /usr/bin/env "$runtime/bin/"
cp "$(dirname "$D8")/apksigner.jar" "$runtime/"
cp -rL "$(python3 -c 'import sysconfig; print(sysconfig.get_path("stdlib"))')" "$runtime/lib/"
# Keep the ELF interpreter at its native absolute path inside the chroot.
cp -L /lib/ld-linux-aarch64.so.1 "$runtime/lib/"
for exe in "$py" /bin/sh /usr/bin/env "$JAVA/bin/java" "$JAVA/lib/server/libjvm.so"; do
    ldd "$exe" | awk '$2 == "=>" && $3 ~ /^\// {print $3}'
done | sort -u | while read -r lib; do cp -L "$lib" "$runtime/lib/aarch64-linux-gnu/"; done
tar -czf "$WORK/runtime.tar.gz" -C "$runtime" --mode='a+rX,u+w' .
sed "s/return \"0\.4\.113\";/return \"$version\";/" \
    "$SRC/interceptor/com/taplus/inject/ClientHealth.java" > "$WORK/ClientHealth.java"
"$JAVA/bin/javac" --release 8 -classpath "$SDK" -d "$WORK/classes" \
    "$ROOT"/tools/aes/src/dev/dragshare/catcher/*.java \
    "$ROOT"/TaplusEnhance-mian/app/src/main/java/com/taplus/inject/{FrameEncoder,AnimatedGif}.java \
    "$ROOT/TaplusEnhance-mian/app/src/main/java/com/taplus/inject/GuideAsset.java" \
    "$ROOT/TaplusEnhance-mian/app/src/main/java/com/taplus/inject/ImageFormat.java" \
    "$ROOT/TaplusEnhance-mian/app/src/main/java/com/taplus/inject/MotionPhoto.java" \
    "$SRC"/interceptor/com/taplus/inject/{AnimatedViewRecorder,BallTouch,CaptureDispatcher,LayoutCapture,LottieRaster,PickedMedia,PressSelection}.java \
    "$WORK/ClientHealth.java"
"$JAVA/bin/jar" cf "$WORK/client-classes.jar" -C "$WORK/classes" com/taplus/inject -C "$WORK/classes" dev/dragshare/catcher
"$JAVA/bin/java" -cp "$D8" com.android.tools.r8.D8 --min-api 29 --output "$WORK/dex" "$WORK/client-classes.jar"
python3 "$SRC/package_module.py" "$WORK/runtime.tar.gz" "$APKTOOL" "$WORK/dex/classes.dex" "$OUT" "$version" "$version_code" "$apk_code"