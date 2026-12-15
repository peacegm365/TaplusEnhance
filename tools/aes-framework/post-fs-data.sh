#!/system/bin/sh
# Run before module mounts where the manager exposes the stock framework here.
export PATH=/system/bin:/system/xbin
mod=${0%/*}
framework=$(cat "$mod/files/framework.path" 2>/dev/null) || exit 0
stock=$(cat "$mod/files/framework.stock.sha256" 2>/dev/null) || exit 0
overlay=$(cat "$mod/files/framework.overlay.sha256" 2>/dev/null) || exit 0
build=$(cat "$mod/files/framework.build" 2>/dev/null) || exit 0
current=$(sha256sum < "$framework" 2>/dev/null | cut -d ' ' -f1)
if [ "$(cat "$mod/files/mount.mode" 2>/dev/null)" = module ]; then
    log="$mod/log/patch.log"
    mkdir -p "$mod/log" || exit 1
    if [ -z "$stock" ] || [ "$build" != "$(getprop ro.build.fingerprint)" ] || [ "$current" != "$stock" ]; then
        : > "$mod/files/framework.repair"
        printf '%s\n' '附加模块自行挂载：系统框架不匹配，未挂载' >> "$log"
        exit 1
    fi
    /system/bin/sh "$mod/files/tools/mount-self.sh" "$mod" "$framework" "$overlay" >> "$log" 2>&1
    exit $?
fi
if [ "$build" = "$(getprop ro.build.fingerprint)" ] &&
   { [ "$current" = "$stock" ] || [ "$current" = "$overlay" ]; }; then
    mkdir -p "$mod/log" || exit 1
    /system/bin/sh "$mod/files/tools/stage-client.sh" "$mod/client.jar" >> "$mod/log/patch.log" 2>&1 || {
        printf '%s\n' '无法准备 /dev 下的 AES 客户端' >> "$mod/log/patch.log"
        exit 1
    }
fi
if [ -n "$current" ] && [ "$current" = "$stock" ]; then
    exit 0
fi
if [ "$build" = "$(getprop ro.build.fingerprint)" ]; then
    if [ -z "$current" ] || [ -z "$stock" ] || [ "$current" = "$overlay" ]; then
        exit 0
    fi
fi
# Leave skip_mount in place until the replacement overlay has been prepared.
: > "$mod/files/framework.repair"
: > "$mod/skip_mount"