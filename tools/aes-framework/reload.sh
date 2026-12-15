#!/system/bin/sh
set -eu
export PATH=/system/bin:/system/xbin
umask 077

BASE=/data/adb
ACTIVE="$BASE/modules/taplus_modules"
STAGED="$BASE/modules_update/taplus_modules"
CLIENT=/dev/taplus/client.jar

fail() { printf '%s\n' "$*" >&2; exit 1; }

check_module() {
    dir=$1
    grep -qx 'id=taplus_modules' "$dir/module.prop" || fail '附加模块标识不符。'
    framework=$(cat "$dir/files/framework.path" 2>/dev/null) || fail '缺少框架路径记录。'
    case "$framework" in
        /system/*/miui-framework.jar) overlay="$dir$framework" ;;
        /system_ext/*/miui-framework.jar|/product/*/miui-framework.jar|/vendor/*/miui-framework.jar)
            overlay="$dir/system$framework" ;;
        *) fail '附加模块的框架路径无效。' ;;
    esac
    [ "$(getprop ro.build.fingerprint)" = "$(cat "$dir/files/framework.build" 2>/dev/null)" ] ||
        fail '系统版本已变更，请重启设备。'
    nsenter -t 1 -m -- cmp -s "$overlay" "$framework" ||
        fail '当前系统尚未挂载同一版增强框架，请重启设备。'
    cmp -s "$dir/client.jar" "$dir/system/etc/taplus/client.jar" || fail 'AES 客户端校验失败。'
}

mode=${1:---active}
if [ "$mode" = --promote ]; then
    # Wait for manager bookkeeping only when it cannot promote the update itself.
    sleep 3
    attempts=0
    while [ "$attempts" -lt 12 ] && [ ! -f "$ACTIVE/update" ]; do
        sleep 1
        attempts=$((attempts + 1))
    done
elif [ "$mode" != --active ]; then
    fail '未知的热重载模式。'
fi

exec 9>"$BASE/.taplus-aes-update.lock"
flock -x 0 <&9
[ -d "$ACTIVE" ] && [ ! -e "$ACTIVE/disable" ] && [ ! -e "$ACTIVE/remove" ] ||
    fail '未找到正在启用的附加模块。'
dir=$ACTIVE
if [ "$mode" = --promote ]; then
    [ -f "$ACTIVE/update" ] || fail '管理器尚未完成更新。'
    dir=$STAGED
fi
prepare_log="$dir/log/install.log"
exec >> "$prepare_log" 2>&1
check_module "$dir"
source="$dir/client.jar"
/system/bin/sh "$dir/files/tools/stage-client.sh" "$source" || fail '无法更新 /dev 下的 AES 客户端。'
for pid in 1 $(pidof zygote zygote64 zygote_next 2>/dev/null || :); do
    nsenter -t "$pid" -m -- cmp -s "$source" "$CLIENT" || fail "应用运行环境 $pid 未看到新版 AES 客户端。"
done
if [ "$mode" = --promote ]; then
    backup=$(mktemp -d "$BASE/.taplus-previous.XXXXXX")
    mv "$ACTIVE" "$backup/module"
    if ! mv "$STAGED" "$ACTIVE"; then
        mv "$backup/module" "$ACTIVE"
        rmdir "$backup"
        fail '无法启用待更新模块，请重启设备。'
    fi
    rm -f "$ACTIVE/update"
    rm -rf "$backup"
fi

# Reopen the logs in the promoted directory before the next app starts.
/system/bin/sh "$ACTIVE/service.sh" --reload 9>&- || printf '%s\n' '挂载成功，但诊断日志刷新失败。' >&2

# Do not force-stop ContentCatcher: system clients keep dead service bindings.
am force-stop com.miui.contentextension >/dev/null 2>&1 || :
printf '%s\n' '更新已热重载，请重新打开目标应用。'
exit 0
