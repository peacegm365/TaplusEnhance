#!/bin/bash
set -u
SRC="/sdcard/Documents/.工程项目/TaplusEnhance"
BUILD=/var/tmp/taplus-enhance-build
AAPT2=/opt/aapt2-arm64/aapt2
RES=/var/tmp/taplus-build-result.txt
LOG=/var/tmp/taplus-build.log
rm -rf "$BUILD/app/src" "$BUILD/app/build.gradle.kts" "$BUILD/build.gradle.kts" "$BUILD/settings.gradle.kts" "$BUILD/gradle.properties"
mkdir -p "$BUILD/app"
cp "$SRC/build.gradle.kts"      "$BUILD/"
cp "$SRC/settings.gradle.kts"   "$BUILD/"
cp "$SRC/gradle.properties"     "$BUILD/"
cp "$SRC/app/build.gradle.kts"  "$BUILD/app/"
cp -R "$SRC/app/src"            "$BUILD/app/"
cd "$BUILD" || { echo 'STATUS=FAILED rc=2 src missing' > "$RES"; exit 2; }
START=$(date +%s)
/opt/gradle-9.9.1/bin/gradle :app:assembleRelease \
  --no-daemon --offline --max-workers=1 --no-configuration-cache \
  -Dorg.gradle.jvmargs='-Xmx2200m -XX:MaxMetaspaceSize=700m' \
  -Pandroid.aapt2FromMavenOverride="$AAPT2" \
  > "$LOG" 2>&1
RC=$?
DUR=$(( $(date +%s) - START ))
APK=$(ls -t app/build/outputs/apk/release/*.apk 2>/dev/null | head -1)
{
  if [ $RC -eq 0 ]; then echo 'STATUS=SUCCESS'; else echo 'STATUS=FAILED'; fi
  echo "rc=$RC duration=${DUR}s"
  echo "apk=$APK"
  echo "log=$LOG"
  grep -a -A6 'What went wrong' "$LOG" | head -14
  grep -a '^e: ' "$LOG" | head -25
} > "$RES"
cat "$RES"
exit $RC
