#!/system/bin/sh
set -eu
umask 022
export PATH=/system/bin:/system/xbin
MOD=$1
WORK="$MOD/files/patch-work"
ROOT="$WORK/runtime"
# 20: unsupported framework, 21: unsupported AES, 22: runtime unavailable,
# 23: old system overlay still active, 24: component generation failed.
cleanup() { umount "$ROOT/proc" 2>/dev/null || :; umount "$ROOT/dev" 2>/dev/null || :; rm -rf "$WORK" || :; }
mount -o rprivate none / || exit 22
mkdir "$WORK"
trap cleanup EXIT
mkdir -p "$ROOT"
tar -xzf "$MOD/files/runtime.tar.gz" -C "$ROOT"
chmod 0755 "$ROOT/bin/"* "$ROOT/java/bin/java" "$ROOT/lib/ld-linux-aarch64.so.1"
mkdir -p "$ROOT/dev" "$ROOT/proc" "$ROOT/tmp" "$ROOT/work" "$ROOT/tools"
mount --bind /dev "$ROOT/dev" || exit 22
mount --bind /proc "$ROOT/proc" || exit 22

# Discover the framework on the active boot class path rather than guessing its partition.
boot=${BOOTCLASSPATH:-}
framework=
if [ -z "$boot" ]; then
    zygotes=$(pidof zygote64 || pidof zygote)
    boot=$(tr '\000' '\n' < "/proc/${zygotes%% *}/environ" | sed -n 's/^BOOTCLASSPATH=//p')
fi
[ -n "$boot" ] || {
    framework_candidates=$(find /system /system_ext /product /vendor -type f -name miui-framework.jar 2>/dev/null || :)
    [ "$(printf '%s\n' "$framework_candidates" | sed '/^$/d' | wc -l)" -eq 1 ] || { echo '无法从启动类路径或系统分区唯一定位 MIUI 框架'; exit 20; }
    boot=$framework_candidates
    framework=$boot
}
if [ -z "$framework" ]; then
    old_ifs=$IFS
    IFS=:
    for path in $boot; do
        case "$path" in */miui-framework.jar)
            [ -z "$framework" ] || { echo 'MIUI 框架路径不唯一'; exit 20; }
            framework=$path ;;
        esac
    done
    IFS=$old_ifs
fi
case "$framework" in
    /system/*|/system_ext/*|/product/*|/vendor/*) relative=${framework#/} ;;
    *) echo "框架分区不受支持：$framework"; exit 20 ;;
esac
[ -r "$framework" ] || { echo "无法读取 MIUI 框架：$framework"; exit 20; }
printf 'MIUI 框架路径：%s\n' "$framework"
# Match the AES service's installed version, including a system-app update.
aes=
verify_manifest=0
query_rc=0
for attempt in 1 2 3; do
    if packages=$(/system/bin/timeout 2 /system/bin/cmd package list packages -f --user 0 com.miui.contentcatcher </dev/null 2> "$WORK/package-query.err"); then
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
fi
case "$aes" in
    /system/*|/system_ext/*|/product/*|/vendor/*|/data/app/*) [ -f "$aes" ] || aes= ;;
    *) aes= ;;
esac
if [ -z "$aes" ]; then
    # Some ROMs reject the package-list Binder call while dumpsys still works.
    /system/bin/timeout 3 /system/bin/dumpsys package com.miui.contentcatcher > "$WORK/aes-package.txt" 2> "$WORK/dumpsys.err" || :
    package_path=$(sed -n 's/^[[:space:]]*codePath=//p' "$WORK/aes-package.txt" | head -n 1)
    case "$package_path" in
        /system/*|/system_ext/*|/product/*|/vendor/*|/data/app/*)
            if [ -f "$package_path" ]; then
                aes=$package_path
            elif [ -f "$package_path/base.apk" ]; then
                aes="$package_path/base.apk"
            fi ;;
    esac
    [ -z "$aes" ] || verify_manifest=1
fi
# Keep the installed APK even if patching requires a different base.
installed_aes=$aes
if [ -z "$aes" ]; then
    : > "$WORK/aes-candidates"
    for partition in /system /system_ext /product /vendor; do
        for dir in "$partition/app" "$partition/priv-app"; do
            [ -d "$dir" ] || continue
            find "$dir" -type f -iname '*contentcatcher*.apk' >> "$WORK/aes-candidates"
        done
    done
    candidates=$(sort -u "$WORK/aes-candidates")
    case "$candidates" in
        ''|*'
'*)
            echo '无法唯一定位系统 AES APK' >&2
            [ -z "$candidates" ] || printf 'AES 候选路径：\n%s\n' "$candidates" >&2
            [ "$query_rc" -eq 0 ] || printf 'AES 包查询失败（退出码 %s）。\n' "$query_rc" >&2
            cat "$WORK/package-query.err" "$WORK/dumpsys.err" >&2
            exit 21 ;;
    esac
    aes=$candidates
    verify_manifest=1
fi
if [ "$#" -eq 1 ] && [ -z "$installed_aes" ]; then
    # Package queries failed. Only trust the ROM path if no update can shadow it.
    if [ -r /data/app ] && [ -x /data/app ]; then
        installed_aes=$aes
        for update in /data/app/*/com.miui.contentcatcher-*/base.apk /data/app/com.miui.contentcatcher-*/base.apk; do
            if [ -f "$update" ]; then
                installed_aes=
                break
            fi
        done
    fi
fi
if [ "$#" -eq 1 ] && [ -n "$installed_aes" ]; then
    if cp "$installed_aes" "$ROOT/work/installed.apk" &&
       timeout 10 chroot "$ROOT" /bin/env -i HOME=/tmp TMPDIR=/tmp /java/bin/java \
           -jar /apksigner.jar verify --print-certs /work/installed.apk > "$WORK/signature.log" 2>&1; then
        signer=$(sed -n 's/^.* certificate SHA-256 digest: //p' "$WORK/signature.log")
        case "$signer" in
            c9009d01ebf9f5d0302bc71b2fe9aa9a47a432bba17308a3111b75d7b2149025) echo 'AES 签名：官方' ;;
            '') echo 'AES 签名：无法验证' ;;
            *) echo 'AES 签名：非官方' ;;
        esac
    elif grep -qx 'DOES NOT VERIFY' "$WORK/signature.log" 2>/dev/null; then
        echo 'AES 签名：非官方'
    else
        echo 'AES 签名：无法验证'
    fi
fi
printf 'AES 底包路径：%s\n' "$aes"
sdk=$(getprop ro.build.version.sdk)
case "$sdk" in ''|*[!0-9]*) echo '无法读取有效的 Android SDK 级别'; exit 22 ;; esac
fingerprint=$(getprop ro.build.fingerprint)
suppress_app_hold=false
for key in taplus_enh_suppress_app_hold taplus_enh_aes_suppress_app_hold; do
    value=$(/system/bin/settings get global "$key" 2>/dev/null || :)
    [ "$value" != true ] || suppress_app_hold=true
done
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
            exit 23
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
        cp "$installed_framework" "$framework_output"
    fi
fi
if [ "$framework_mode" != reuse ]; then
    cp "$framework" "$ROOT/work/framework.jar"
fi

# Only rebuild the selected AES bytecode when its inputs change.
client_key="$sdk $(file_hash "$aes") $(file_hash "$MOD/files/tools/patch_client.py") $suppress_app_hold"
cached_client="$installed/system/etc/taplus/client.jar"
if [ "$framework_mode" != patch ] && [ "$client_key" = "$(read_marker client.base.key)" ] && [ -f "$cached_client" ]; then
    cp "$cached_client" "$ROOT/work/base-client.jar"
else
    cp "$aes" "$ROOT/work/aes.apk"
fi
cp "$MOD"/files/tools/* "$ROOT/tools/"
# Probe execution before patching; only report version commands if the probe fails.
if ! chroot "$ROOT" /bin/env -i PATH=/bin HOME=/tmp TMPDIR=/tmp /bin/sh -c '/bin/python3 -V && /java/bin/java -version' > "$WORK/runtime-check.log" 2>&1; then
    echo '无法启动补丁运行环境' >&2
    cat "$WORK/runtime-check.log" >&2
    exit 22
fi
chroot "$ROOT" /bin/env -i PATH=/bin HOME=/tmp TMPDIR=/tmp /bin/sh /tools/repair.sh "$sdk" "$verify_manifest" "$framework_mode" "$suppress_app_hold"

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
