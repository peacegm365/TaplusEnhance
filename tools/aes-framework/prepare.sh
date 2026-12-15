#!/system/bin/sh
set -eu
umask 022
export PATH=/system/bin:/system/xbin
MOD=$1
WORK="$MOD/files/patch-work"
ROOT="$WORK/runtime"
cleanup() { umount "$ROOT/proc" 2>/dev/null || :; umount "$ROOT/dev" 2>/dev/null || :; rm -rf "$WORK"; }
mount -o rprivate none /
mkdir "$WORK"
trap cleanup EXIT
mkdir -p "$ROOT"
tar -xzf "$MOD/files/runtime.tar.gz" -C "$ROOT"
chmod 0755 "$ROOT/bin/"* "$ROOT/java/bin/java" "$ROOT/lib/ld-linux-aarch64.so.1"
mkdir -p "$ROOT/dev" "$ROOT/proc" "$ROOT/tmp" "$ROOT/work" "$ROOT/tools"
mount --bind /dev "$ROOT/dev"
mount --bind /proc "$ROOT/proc"

# Discover the framework on the active boot class path rather than guessing its partition.
boot=${BOOTCLASSPATH:-}
framework=
if [ -z "$boot" ]; then
    zygotes=$(pidof zygote64 || pidof zygote)
    boot=$(tr '\000' '\n' < "/proc/${zygotes%% *}/environ" | sed -n 's/^BOOTCLASSPATH=//p')
fi
[ -n "$boot" ] || {
    framework_candidates=$(find /system /system_ext /product /vendor -type f -name miui-framework.jar 2>/dev/null || :)
    [ "$(printf '%s\n' "$framework_candidates" | sed '/^$/d' | wc -l)" -eq 1 ] || { echo '无法从启动类路径或系统分区唯一定位 MIUI 框架'; exit 1; }
    boot=$framework_candidates
    framework=$boot
}
if [ -z "$framework" ]; then
    old_ifs=$IFS
    IFS=:
    for path in $boot; do
        case "$path" in */miui-framework.jar)
            [ -z "$framework" ] || { echo 'MIUI 框架路径不唯一'; exit 1; }
            framework=$path ;;
        esac
    done
    IFS=$old_ifs
fi
case "$framework" in
    /system/*|/system_ext/*|/product/*|/vendor/*) relative=${framework#/} ;;
    *) echo "框架分区不受支持：$framework"; exit 1 ;;
esac
[ -f "$framework" ]
# An update in /data/app does not stand in for the factory AES on the ROM.
aes=
verify_manifest=0
query_rc=0
for attempt in 1 2 3; do
    if packages=$(/system/bin/timeout 2 /system/bin/cmd package list packages -f --factory-only --user 0 com.miui.contentcatcher </dev/null 2> "$WORK/package-query.err"); then
        query_rc=0
        break
    else
        query_rc=$?
    fi
    # The package service can temporarily reject the Binder call during installation.
    [ "$attempt" -eq 3 ] || sleep 0.25
done
if [ "$query_rc" -eq 0 ]; then
    aes=$(printf '%s\n' "$packages" | sed -n 's/^package:\(.*\)=com\.miui\.contentcatcher$/\1/p')
    [ "$attempt" -eq 1 ] || printf '工厂包查询在第 %s 次尝试后恢复。\n' "$attempt"
    printf '工厂包查询输出：%s\n' "$packages"
else
    printf '工厂包查询在 %s 次尝试后仍不可用，退出码：%s\n' "$attempt" "$query_rc"
    [ -z "$packages" ] || printf '查询标准输出：%s\n' "$packages"
fi
if [ -s "$WORK/package-query.err" ]; then
    printf '查询错误输出：\n'
    cat "$WORK/package-query.err"
fi
case "$aes" in
    /system/*|/system_ext/*|/product/*|/vendor/*) [ -f "$aes" ] || aes= ;;
    *) aes= ;;
esac
if [ -z "$aes" ]; then
    printf '从系统分区查找 AES 候选 APK，并在修补前核对清单包名。\n'
    : > "$WORK/aes-candidates"
    for partition in /system /system_ext /product /vendor; do
        for dir in "$partition/app" "$partition/priv-app"; do
            [ -d "$dir" ] || continue
            find "$dir" -type f -iname '*contentcatcher*.apk' >> "$WORK/aes-candidates"
        done
    done
    candidates=$(sort -u "$WORK/aes-candidates")
    printf 'AES 候选路径：\n%s\n' "$candidates"
    case "$candidates" in
        ''|*'
'*) echo '无法唯一定位系统 AES APK'; exit 1 ;;
    esac
    aes=$candidates
    verify_manifest=1
fi
sdk=$(getprop ro.build.version.sdk)
case "$sdk" in ''|*[!0-9]*) echo '无法读取有效的 Android SDK 级别'; exit 1 ;; esac
fingerprint=$(getprop ro.build.fingerprint)
installed=${2:-/data/adb/modules/taplus_modules}
case "$relative" in
    system/*) overlay="system/${relative#system/}" ;;
    *) overlay="system/$relative" ;;
esac
installed_framework="$installed/$overlay"
file_hash() { sha256sum < "$1" | cut -d ' ' -f1; }
read_marker() { cat "$installed/files/$1" 2>/dev/null || cat "$installed/$1" 2>/dev/null || :; }
current_hash=$(file_hash "$framework")
[ -n "$current_hash" ]
stock_hash=$current_hash
framework_mode=patch
framework_output="$ROOT/work/patched-framework.jar"
loader_key=$(file_hash "$MOD/files/tools/patch_factory.py")
if [ -f "$installed_framework" ]; then
    installed_hash=$(file_hash "$installed_framework")
    saved_stock=$(read_marker framework.stock.sha256)
    saved_overlay=$(read_marker framework.overlay.sha256)
    saved_build=$(read_marker framework.build)
    if [ "$current_hash" = "$installed_hash" ]; then
        if [ -n "$saved_build" ] && [ "$saved_build" != "$fingerprint" ]; then
            echo '系统版本已变更，但仍只能看到旧框架叠加层，请先停用附加模块并重启。'
            exit 1
        fi
        stock_hash=$saved_stock
        framework_mode=migrate
    elif [ "$current_hash" = "$saved_stock" ] && [ "$installed_hash" = "$saved_overlay" ] &&
        [ "$loader_key" = "$(read_marker framework.loader.key)" ]; then
        framework_mode=reuse
    fi
    if [ "$framework_mode" = migrate ] && [ "$installed_hash" = "$saved_overlay" ] &&
        [ "$loader_key" = "$(read_marker framework.loader.key)" ]; then
        framework_mode=reuse
    fi
    if [ "$framework_mode" = reuse ]; then
        framework_output="$installed_framework"
    fi
fi
if [ "$framework_mode" != reuse ]; then
    cp "$framework" "$ROOT/work/framework.jar"
fi

# Only rebuild the factory AES bytecode when its inputs change.
client_key="$sdk $(file_hash "$aes") $(file_hash "$MOD/files/tools/patch_client.py")"
cached_client="$installed/system/etc/taplus/client.jar"
if [ "$framework_mode" != patch ] && [ "$client_key" = "$(read_marker client.base.key)" ] && [ -f "$cached_client" ]; then
    cp "$cached_client" "$ROOT/work/base-client.jar"
else
    cp "$aes" "$ROOT/work/aes.apk"
fi
cp "$MOD"/files/tools/* "$ROOT/tools/"
chroot "$ROOT" /bin/env -i PATH=/bin HOME=/tmp TMPDIR=/tmp /bin/sh /tools/repair.sh "$sdk" "$verify_manifest" "$framework_mode"

mkdir -p "$WORK/overlay/$(dirname "$overlay")" "$WORK/overlay/system/etc/taplus"
cp "$framework_output" "$WORK/overlay/$overlay"
cp "$ROOT/work/client.jar" "$WORK/overlay/system/etc/taplus/client.jar"
find "$WORK/overlay" -type d -exec chmod 0755 {} +
chmod 0644 "$WORK/overlay/$overlay"
chmod 0444 "$WORK/overlay/system/etc/taplus/client.jar"
# Keep the final system overlay directories searchable by app UIDs, not just
# the temporary tree. The installer can inherit a restrictive umask.
mkdir -p "$MOD/$(dirname "$overlay")" "$MOD/system/etc/taplus"
find "$MOD/system" -type d -exec chmod 0755 {} +
if ! cmp -s "$WORK/overlay/$overlay" "$MOD/$overlay"; then
    mv -f "$WORK/overlay/$overlay" "$MOD/$overlay"
fi
mv -f "$WORK/overlay/system/etc/taplus/client.jar" "$MOD/system/etc/taplus/client.jar"
cp "$MOD/system/etc/taplus/client.jar" "$WORK/client.jar"
chmod 0444 "$WORK/client.jar"
mv -f "$WORK/client.jar" "$MOD/client.jar"
printf '%s\n' "$framework" > "$MOD/files/framework.path"
printf '%s\n' "$stock_hash" > "$MOD/files/framework.stock.sha256"
printf '%s\n' "$(file_hash "$MOD/$overlay")" > "$MOD/files/framework.overlay.sha256"
printf '%s\n' "$fingerprint" > "$MOD/files/framework.build"
printf '%s\n' "$loader_key" > "$MOD/files/framework.loader.key"
printf '%s\n' "$client_key" > "$MOD/files/client.base.key"
