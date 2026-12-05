#!/system/bin/sh
# 在 unshare -m 私有挂载命名空间里执行：
#   挂载 dev/proc/sys + /sdcard -> chroot Ubuntu rootfs -> gradle assembleRelease
# 输出会被 编译.sh 收集到日志；成功时打印 APK: / COPIED:
set -u

CHANNEL="${1:-release}"
TARGET_VERSION="${2:-}"
TARGET_VERSION=$(printf '%s' "$TARGET_VERSION" | sed 's/^v//' | tr ' ' '_')

R=/data/local/linux-dev/rootfs
SRC="/sdcard/Documents/.Code/TaplusEnhance/TaplusEnhance-mian"
BUILD=/var/tmp/taplus-enhance-build
AAPT2=/opt/aapt2-arm64/aapt2
STAGE=/var/tmp/taplus-stage

OUT_DIR="/sdcard/Documents/.Code/TaplusEnhance/_out/apks"
VERSION=$(sed -n 's/.*moduleBaseVersion[ \t]*=[ \t]*"\([^"]*\)".*/\1/p' "$SRC/app/build.gradle.kts" | head -n 1)
[ -n "$VERSION" ] || VERSION=0.0
VERSION="$VERSION-alpha"

say() { printf '%s\n' "$1"; }

[ -d "$SRC/app/src" ] || { say 'ERROR: 工程源码不存在'; exit 2; }
[ -x "$R/bin/bash" ] || { say 'ERROR: rootfs 不可用'; exit 2; }

mount -o rprivate none / 2>/dev/null
for d in dev proc sys; do mount --bind /$d "$R/$d" 2>/dev/null; done
mount --bind /storage/emulated/0 "$R/sdcard" 2>/dev/null

# 构建脚本写进 rootfs（不进 sdcard，避免污染工程）
cat > "$R/var/tmp/taplus-inner.sh" <<'INNER'
#!/bin/bash
set -u
SRC=/sdcard/Documents/.Code/TaplusEnhance/TaplusEnhance-mian
BUILD=/var/tmp/taplus-enhance-build
AAPT2=/opt/aapt2-arm64/aapt2
STAGE=/var/tmp/taplus-stage

rm -rf "$BUILD/app/src" "$BUILD/app/vendor" "$BUILD/app/build.gradle.kts" "$BUILD/build.gradle.kts" "$BUILD/settings.gradle.kts" "$BUILD/gradle.properties"
mkdir -p "$BUILD/app"

cp "$SRC/build.gradle.kts"      "$BUILD/"
cp "$SRC/settings.gradle.kts"   "$BUILD/"
cp "$SRC/gradle.properties"     "$BUILD/"
cp "$SRC/app/build.gradle.kts"  "$BUILD/app/"
cp -R "$SRC/app/src"            "$BUILD/app/"
# PP-OCRv5 native build inputs: ncnn headers, library and cmake package.
if [ -d "$SRC/app/vendor" ]; then cp -R "$SRC/app/vendor" "$BUILD/app/"; fi

cd "$BUILD" || { echo 'ERROR: 无法进入构建目录'; exit 2; }

/opt/gradle-9.9.1/bin/gradle :app:assembleRelease \
  --no-daemon --max-workers=1 --no-configuration-cache \
  -Dorg.gradle.jvmargs='-Xmx2200m -XX:MaxMetaspaceSize=700m' \
  -Pandroid.aapt2FromMavenOverride="$AAPT2" \
  -PmoduleVersionName="$TARGET_VERSION"
RC=$?
[ $RC -eq 0 ] || exit $RC

APK=$(ls -t app/build/outputs/apk/release/*.apk 2>/dev/null | head -1)
[ -n "$APK" ] || { echo 'ERROR: 没有产出 APK'; exit 3; }
APK=$(readlink -f "$APK")
[ -f "$APK" ] || { echo 'ERROR: APK 路径无效'; exit 3; }

echo "APK: $APK"

rm -rf "$STAGE"
mkdir -p "$STAGE/app"
cp -R "$BUILD/app/build/outputs/apk" "$STAGE/app/"
exit 0
INNER
chmod 755 "$R/var/tmp/taplus-inner.sh"

chroot "$R" /usr/bin/env -i \
  PATH=/usr/lib/jvm/java-21-openjdk-arm64/bin:/opt/gradle-9.9.1/bin:/opt/aapt2-arm64:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
  LD_LIBRARY_PATH=/usr/lib/x86_64-linux-gnu:/usr/lib/aarch64-linux-gnu:/lib/aarch64-linux-gnu \
  HOME=/root LANG=C.UTF-8 TMPDIR=/tmp \
  JAVA_HOME=/usr/lib/jvm/java-21-openjdk-arm64 \
  ANDROID_HOME=/opt/android-sdk ANDROID_SDK_ROOT=/opt/android-sdk \
  GRADLE_USER_HOME=/root/.gradle \
  TARGET_VERSION="$TARGET_VERSION" \
  /bin/bash /var/tmp/taplus-inner.sh
RC=$?
[ $RC -eq 0 ] || exit $RC

# 产物从 rootfs 挪到共享存储（rootfs 里的路径在宿主上同名可见）
STAGED=$(find "$R/var/tmp/taplus-stage" -name '*.apk' 2>/dev/null | head -1)
[ -n "$STAGED" ] || { echo 'ERROR: 暂存产物缺失'; exit 4; }

mkdir -p "$OUT_DIR"
DEST="$OUT_DIR/TaplusEnhance-$TARGET_VERSION-$(date '+%Y%m%d-%H%M%S').apk"
cp -f "$STAGED" "$DEST"
[ -f "$DEST" ] || { echo 'ERROR: 产物落地失败'; exit 5; }
chmod 664 "$DEST"

echo "COPIED: $DEST"
say "BUILD_OK channel=$CHANNEL rc=0"
exit 0