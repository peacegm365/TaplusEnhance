#!/system/bin/sh
# 在管理器挂载阶段之后检查当前命名空间，并更新管理器显示的模块详情。
MODDIR=${0%/*}
export PATH=/system/bin:/system/xbin
umask 077
mode=${1:-}
mkdir -p "$MODDIR/log" || exit 1
# 热重载只刷新状态与日志，不清理正在使用的媒体缓存。
if [ -z "$mode" ]; then
    rm -rf /data/media/0/Download/TaplusCache 2>/dev/null || :
fi
framework=$(cat "$MODDIR/files/framework.path" 2>/dev/null)
case "$framework" in
    /system/*) overlay="$MODDIR/system/${framework#/system/}" ;;
    /system_ext/*|/product/*|/vendor/*) overlay="$MODDIR/system${framework}" ;;
    *) overlay= ;;
esac
client=/dev/taplus/client.jar
mount_mode=$(cat "$MODDIR/files/mount.mode" 2>/dev/null)
status=未就绪
reason='未检测到完整的增强组件'
if [ -n "$overlay" ] && [ -f "$overlay" ] &&
    nsenter -t 1 -m -- cmp -s "$overlay" "$framework" &&
    [ -f "$MODDIR/system/etc/taplus/client.jar" ] &&
    nsenter -t 1 -m -- cmp -s "$MODDIR/system/etc/taplus/client.jar" "$client"; then
    status=已挂载
    reason='文件校验通过，DEX 是否加载以传送门握手为准'
fi

log_mount_view() {
    name=$1
    pid=$2
    if [ -z "$overlay" ] || [ ! -f "$overlay" ]; then
        framework_state=缺少叠加文件
    elif nsenter -t "$pid" -m -- cmp -s "$overlay" "$framework"; then
        framework_state=一致
    else
        framework_state=不可见或不一致
    fi
    if ! nsenter -t "$pid" -m -- test -f "$client"; then
        client_state=不可见
    elif nsenter -t "$pid" -m -- cmp -s "$MODDIR/system/etc/taplus/client.jar" "$client"; then
        client_state=一致
    else
        client_state=不可读或不一致
    fi
    printf '运行环境：%s pid=%s namespace=%s 框架=%s 客户端=%s\n' \
        "$name" "$pid" "$(readlink "/proc/$pid/ns/mnt" 2>/dev/null)" "$framework_state" "$client_state"
    nsenter -t "$pid" -m -- ls -ldZ "${client%/*}" "$client" 2>&1
}

if [ -f "$MODDIR/files/framework.repair" ]; then
    status=需要修复
    reason='检测到系统框架变更，原增强叠加层已停止启用'
    if [ -f "$framework" ] && [ -n "$overlay" ] && ! cmp -s "$overlay" "$framework"; then
        if timeout 300 unshare -m /system/bin/sh "$MODDIR/files/prepare.sh" "$MODDIR" "$MODDIR" >> "$MODDIR/log/patch.log" 2>&1; then
            [ "$mount_mode" = module ] || rm -f "$MODDIR/skip_mount"
            rm -f "$MODDIR/files/framework.repair"
            status=待重启
            reason='新系统框架已修补，下次开机挂载'
        else
            reason='新系统框架修补失败，详见 log/patch.log'
        fi
    fi
fi

# Magisk and KernelSU read module.prop for the module details page.
if [ -f "$MODDIR/module.prop" ]; then
    display_status='❌未挂载'
    [ "$status" != 已挂载 ] || display_status='✅已挂载。'
    awk -v state="$display_status" '
        /^description=/ { sub(/( [|] | )挂载状态：.*/, ""); print $0 " 挂载状态：" state; next }
        { print }
    ' "$MODDIR/module.prop" > "$MODDIR/files/module.prop.tmp" &&
        mv "$MODDIR/files/module.prop.tmp" "$MODDIR/module.prop"
fi
# A hot install replaces module.prop with the packaged copy, so the status line is
# rewritten on demand as well as at boot.
if [ "$mode" = --status ]; then
    printf '状态刷新：%s（%s）\n' "$status" "$reason"
    exit 0
fi
{
    printf '\n检查时间：%s（%s）\n' "$(date '+%Y-%m-%d %H:%M:%S')" "${mode:---boot}"
    printf '模块版本：%s；挂载方式：%s\n' "$(sed -n 's/^version=//p' "$MODDIR/module.prop")" "${mount_mode:-manager}"
    printf '系统版本：%s\n' "$(getprop ro.build.fingerprint)"
    printf '挂载状态：%s（%s）\n' "$status" "$reason"
    printf '框架入口：%s；客户端入口：%s\n' "$framework" "$client"
    log_mount_view init 1
    for pid in $(pidof zygote zygote64 zygote_next 2>/dev/null); do log_mount_view zygote "$pid"; done
    for pid in $(pidof com.miui.contentextension 2>/dev/null); do log_mount_view 传送门 "$pid"; done
} >> "$MODDIR/log/patch.log"

# The patched client runs under app UIDs. Collect only its diagnostic tags from logd here.
if [ -f "$MODDIR/files/media-log.pid" ]; then
    previous=$(cat "$MODDIR/files/media-log.pid")
    case "$previous" in
        ''|*[!0-9]*) ;;
        *) if [ "/proc/$previous/exe" -ef /system/bin/logcat ] &&
               [ "/proc/$previous/cwd" -ef "$MODDIR/log" ]; then
               kill "$previous" 2>/dev/null || :
           fi ;;
    esac
fi

# Keep both the loader/handshake diagnostics and the media events in the rolling log.
# logcat -f buffers writes on HyperOS. Stream stdout instead.
(
    cd "$MODDIR/log" || exit 1
    if [ "$mode" = --reload ]; then set -- -T 1; else set --; fi
    {
        /system/bin/logcat -b main -v threadtime "$@" \
            TaplusPickedMedia:I TaplusMediaRoute:I TaplusInjector:W '*:S' </dev/null 2>>patch.log &
        reader=$!
        printf '%s\n' "$reader" > "$MODDIR/files/media-log.pid"
        wait "$reader"
    } | (
        export LC_ALL=C
        size=0
        if [ -f media.log ]; then
            size=$(wc -c < media.log)
        fi
        while IFS= read -r line; do
            bytes=$((${#line} + 1))
            if [ "$((size + bytes))" -gt 1048576 ]; then
                for index in 2 1; do
                    if [ -f "media.log.$index" ]; then
                        mv -f "media.log.$index" "media.log.$((index + 1))" || exit 1
                    fi
                done
                mv -f media.log media.log.1 || exit 1
                size=0
            fi
            printf '%s\n' "$line" >> media.log || exit 1
            size=$((size + bytes))
        done
    )
) </dev/null >/dev/null 2>&1 &
