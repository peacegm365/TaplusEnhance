#!/system/bin/sh
# 在管理器挂载阶段之后检查当前命名空间，并更新管理器显示的模块详情。
MODDIR=${0%/*}
export PATH=/system/bin:/system/xbin
umask 077
. "$MODDIR/files/tools/mount-ns.sh"
mode=${1:-}
prop="$MODDIR/module.prop"
status_prop="$MODDIR/files/status.prop"

# sed -i 不能替换挂载点。只卸下本模块的显示副本，渠道变更写回原文件。
refresh_prop() {
    if [ -f "$status_prop" ] && in_mount_ns 1 test "$prop" -ef "$status_prop"; then
        in_mount_ns 1 umount "$prop" || return 1
        [ -n "$display_status" ] || display_status=$(sed -n 's/^description=.* 挂载状态：//p' "$status_prop")
    fi
    if [ -n "$1" ]; then
        sed -i "s|^updateJson=.*|updateJson=$1|" "$prop" || return 1
    fi
    if [ ! -d /data/adb/service.d ] && [ -n "$display_status" ]; then
        sed "/^description=/s/$/ 挂载状态：$display_status/" "$prop" > "$status_prop" &&
            chmod 0644 "$status_prop" &&
            in_mount_ns 1 mount -o bind "$status_prop" "$prop"
    fi
}

sync_update_channel() {
    local base feed current
    base='https://gitlab.com/FengGuan/TaplusEnhance/-/raw/main'
    current=$(sed -n 's/^updateJson=//p' "$prop") || return
    case "$current" in
        "$base/update.json"|"$base/update-beta.json") ;;
        *) return 0 ;; # 保留打包时指定的自定义更新源。
    esac
    case "$(settings get global taplus_enh_update_prerelease 2>/dev/null)" in
        true) feed=update-beta.json ;;
        false|null) feed=update.json ;;
        *) return 1 ;;
    esac
    [ "$current" = "$base/$feed" ] || refresh_prop "$base/$feed"
}

if [ "$mode" = --channel ]; then
    sync_update_channel
    exit $?
fi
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
visible_in() {
    [ -f "$overlay" ] && [ -f "$MODDIR/system/etc/taplus/client.jar" ] &&
        in_mount_ns "$1" cmp -s "$overlay" "$framework" &&
        in_mount_ns "$1" cmp -s "$MODDIR/system/etc/taplus/client.jar" "$client"
}
zygotes=$(pidof zygote zygote64 zygote_next 2>/dev/null)
if visible_in 1 && [ -n "$zygotes" ]; then
    status=已挂载
    reason='init 与 Zygote 文件校验通过，DEX 是否加载以传送门握手为准'
    for pid in $zygotes; do
        if ! visible_in "$pid"; then
            status=未就绪
            reason="Zygote $pid 未看到匹配的框架和客户端"
            break
        fi
    done
fi

log_mount_view() {
    name=$1
    pid=$2
    if [ -z "$overlay" ] || [ ! -f "$overlay" ]; then
        framework_state=缺少叠加文件
    elif in_mount_ns "$pid" cmp -s "$overlay" "$framework"; then
        framework_state=一致
    else
        framework_state=不可见或不一致
    fi
    if ! in_mount_ns "$pid" test -f "$client"; then
        client_state=不可见
    elif in_mount_ns "$pid" cmp -s "$MODDIR/system/etc/taplus/client.jar" "$client"; then
        client_state=一致
    else
        client_state=不可读或不一致
    fi
    printf '运行环境：%s pid=%s namespace=%s 框架=%s 客户端=%s\n' \
        "$name" "$pid" "$(readlink "/proc/$pid/ns/mnt" 2>/dev/null)" "$framework_state" "$client_state"
    in_mount_ns "$pid" ls -ldZ "${client%/*}" "$client" 2>&1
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

if [ -f "$prop" ]; then
    display_status='❌未挂载'
    [ "$status" != 已挂载 ] || display_status='✅已挂载。'
    if [ ! -d /data/adb/service.d ]; then
        refresh_prop || printf '%s\n' '无法挂载模块状态描述' >> "$MODDIR/log/patch.log"
    elif [ -x /data/adb/ksud ]; then
        base_description=$(sed -n 's/^description=//p' "$prop" | head -n 1 | sed 's/ 挂载状态：.*$//')
        display_description="$base_description 挂载状态：$display_status"
        KSU_MODULE=taplus_modules /data/adb/ksud module config set --temp override.description "$display_description" >/dev/null 2>&1 || :
    fi
fi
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
    for pid in $zygotes; do log_mount_view zygote "$pid"; done
    for pid in $(pidof com.miui.contentextension 2>/dev/null); do log_mount_view 传送门 "$pid"; done
} >> "$MODDIR/log/patch.log"

# 热更新会移走整个旧目录，不能依赖新目录里的 PID 文件。只回收本模块的日志管道。
for reader in $(pidof logcat 2>/dev/null); do
    [ "/proc/$reader/exe" -ef /system/bin/logcat ] || continue
    case "$(readlink "/proc/$reader/fd/2" 2>/dev/null)" in
        "$MODDIR/log/patch.log"*|/data/adb/ksu/hot_install_trash/taplus_modules.*/log/patch.log*|/data/adb/.taplus-previous.*/module/log/patch.log*)
            grep -aFq 'TaplusPickedMedia:I' "/proc/$reader/cmdline" 2>/dev/null && kill "$reader" 2>/dev/null ;;
    esac
done

# Keep both the loader/handshake diagnostics and the media events in the rolling log.
# logcat -f buffers writes on HyperOS. Stream stdout instead.
(
    cd "$MODDIR/log" || exit 1
    if [ "$mode" = --reload ]; then set -- -T 1; else set --; fi
    /system/bin/logcat -b main -v threadtime "$@" \
        TaplusPickedMedia:I TaplusMediaRoute:I TaplusInjector:W TaplusUpdateChannel:I '*:S' </dev/null 2>>patch.log | (
        export LC_ALL=C
        # 开机时 SettingsProvider 可能晚于模块服务就绪。
        attempts=0
        until sync_update_channel || [ "$attempts" -ge 30 ]; do
            sleep 2
            attempts=$((attempts + 1))
        done
        size=0
        if [ -f media.log ]; then
            size=$(wc -c < media.log)
        fi
        exec 3>>media.log
        while IFS= read -r line; do
            # 日志只负责唤醒，渠道由系统设置决定，不读取日志中的地址。
            case "$line" in
                *' I TaplusUpdateChannel: refresh') sync_update_channel; continue ;;
            esac
            bytes=$((${#line} + 1))
            if [ "$((size + bytes))" -gt 1048576 ]; then
                for index in 2 1; do
                    if [ -f "media.log.$index" ]; then
                        mv -f "media.log.$index" "media.log.$((index + 1))" || exit 1
                    fi
                done
                mv -f media.log media.log.1 || exit 1
                exec 3>>media.log
                size=0
            fi
            printf '%s\n' "$line" >&3 || exit 1
            size=$((size + bytes))
        done
    )
) </dev/null >/dev/null 2>&1 &
