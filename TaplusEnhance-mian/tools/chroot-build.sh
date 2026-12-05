#!/system/bin/sh
R=/data/local/linux-dev.removed.230002/rootfs
mount -o rprivate none / 2>/dev/null
for d in dev proc sys; do mount --bind /$d $R/$d 2>/dev/null; done
mount --bind /storage/emulated/0 $R/sdcard 2>/dev/null
exec chroot "$R" /usr/bin/env -i \
  PATH=/usr/lib/jvm/java-21-openjdk-arm64/bin:/opt/gradle-9.9.1/bin:/opt/aapt2-arm64:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
  HOME=/root LANG=C.UTF-8 TMPDIR=/tmp \
  JAVA_HOME=/usr/lib/jvm/java-21-openjdk-arm64 \
  ANDROID_HOME=/opt/android-sdk ANDROID_SDK_ROOT=/opt/android-sdk \
  GRADLE_USER_HOME=/root/.gradle \
  /bin/bash /var/tmp/taplus-build-run.sh
