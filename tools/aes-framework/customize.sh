#!/system/bin/sh
SKIPUNZIP=0
SKIPMOUNT=false
umask 077

[ -n "${MODPATH:-}" ] || abort '请通过 Magisk、KernelSU 或 APatch 的模块管理器安装此 ZIP。'
prepare_log="$MODPATH/log/install.log"
rm -f "$prepare_log"
if [ "${KSU:-}" = true ] || [ -n "${KSU_VER:-${KSU_VER_CODE:-}}" ]; then
    manager="KernelSU ${KSU_VER:-${KSU_VER_CODE:-版本未知}}"
elif [ "${APATCH:-}" = true ] || [ -n "${APATCH_VER:-${APATCH_VER_CODE:-}}" ]; then
    manager="APatch ${APATCH_VER:-${APATCH_VER_CODE:-版本未知}}"
elif [ -n "${MAGISK_VER:-${MAGISK_VER_CODE:-}}" ]; then
    manager="Magisk ${MAGISK_VER:-$MAGISK_VER_CODE}"
else
    manager=
fi
[ -z "$manager" ] || ui_print "Root 管理器：$manager"

fail_install() {
    failure_code=$1
    message=$2
    printf '\n安装结果：%s\n原因：%s\n' "$failure_code" "$message" 2>/dev/null >> "$prepare_log" || :
    report_name="taplus-install-$(date '+%Y%m%d-%H%M%S')-$$.log"
    report_path=
    report_dir=/data/media/0/Download/TaplusLogs
    if mkdir -p "$report_dir" && chmod 0755 "$report_dir" &&
        cp "$prepare_log" "$report_dir/$report_name" && chmod 0644 "$report_dir/$report_name"; then
        report_path="/storage/emulated/0/Download/TaplusLogs/$report_name"
    elif cp "$prepare_log" "/data/local/tmp/$report_name"; then
        report_path="/data/local/tmp/$report_name"
    fi 2>/dev/null
    ui_print "$message"
    case "$failure_code" in
        23) ui_print '请停用旧附加模块并重启，再安装本版本。' ;;
        2) ui_print '请从项目 Releases 重新下载完整的附加模块 ZIP 后再安装。' ;;
    esac
    if [ "${aes_unofficial:-}" = true ]; then
        [ -z "$report_path" ] || ui_print "本地诊断日志：$report_path"
        abort '附加模块未安装完成。非官方 AES 不受支持，请勿反馈。'
    fi
    ui_print '反馈入口：https://github.com/peacegm365/TaplusEnhance/issues/new'
    ui_print '请附上设备型号、完整系统版本、模块版本、当前 Root 管理器名称和版本，以及管理器中本次的完整安装日志。'
    if [ -n "$report_path" ]; then
        ui_print "请同时附上模块诊断日志：$report_path"
    else
        ui_print '未能另存模块诊断日志。'
    fi
    case "$failure_code" in
        20) ui_print '框架不兼容：如日志列出了框架路径，请另附该处的原始 miui-framework.jar，不要导出旧模块叠加后的文件。' ;;
        21) ui_print 'AES 不兼容：如日志列出了 AES 底包路径，请另附该原始 APK；若使用更新版，请附更新版 APK。' ;;
    esac
    abort '附加模块未安装完成。'
}

mkdir -p "$MODPATH/log" || fail_install 3 '无法创建安装日志目录。'
{
    printf '安装时间：%s\n' "$(date '+%Y-%m-%d %H:%M:%S')"
    printf '设备：%s %s\n' "$(getprop ro.product.manufacturer)" "$(getprop ro.product.model)"
    printf '系统版本：%s\n' "$(getprop ro.build.version.incremental)"
    printf '系统指纹：%s\n' "$(getprop ro.build.fingerprint)"
    printf '模块版本：%s\n' "$(sed -n 's/^version=//p' "$MODPATH/module.prop")"
    if [ -n "$manager" ]; then
        printf 'Root 管理器：%s\n' "$manager"
    fi
} > "$prepare_log" || fail_install 3 '无法写入安装日志。'
[ -x /system/bin/sh ] || fail_install 22 '无法启动组件准备环境：缺少 Android 系统 Shell。'
for file in files/runtime.tar.gz files/tools/apktool.jar files/tools/media.dex files/prepare.sh files/tools/status-check.sh uninstall.sh post-fs-data.sh emulated-soft-reboot.sh files/tools/repair.sh files/tools/check_interface.py files/tools/patch_factory.py files/tools/patch_client.py files/tools/merge_framework.py files/tools/mount-ns.sh files/tools/stage-client.sh files/tools/reload.sh; do
    [ -f "$MODPATH/$file" ] || fail_install 2 "安装包不完整：缺少 $file。"
done

active=/data/adb/modules/taplus_modules
if [ -f "$active/module.prop" ]; then
    mount_mode=$(cat "$active/files/mount.mode" 2>/dev/null || :)
else
    ui_print '音量加  附加模块自行挂载（默认）'
    ui_print '音量减  由管理器挂载'
    ui_print '8 秒内未按键将由附加模块自行挂载。'
    mount_mode=$(timeout 8 /system/bin/getevent -ql 2>/dev/null | awk '
        /EV_KEY[[:space:]]+KEY_VOLUMEUP[[:space:]]+DOWN/ { print "module"; exit }
        /EV_KEY[[:space:]]+KEY_VOLUMEDOWN[[:space:]]+DOWN/ { print "manager"; exit }
    ')
fi
case "$mount_mode" in manager) ;; *) mount_mode=module ;; esac
[ "$mount_mode" != module ] || [ -f "$MODPATH/files/tools/mount-self.sh" ] || fail_install 2 '安装包不完整：缺少自行挂载脚本。'
printf '%s\n' "$mount_mode" > "$MODPATH/files/mount.mode" || fail_install 3 '无法保存挂载方式。'
: > "$MODPATH/skip_mount" 2>/dev/null || fail_install 3 '无法创建模块挂载标记。'
rm -rf "$MODPATH/system" "$MODPATH/files/patch-work" "$MODPATH/client.jar" "$MODPATH/files/framework.path"
ui_print '正在检查系统兼容性并准备增强组件…'
status=0
timeout 300 unshare -m /system/bin/sh "$MODPATH/files/prepare.sh" "$MODPATH" >> "$prepare_log" 2>&1 || status=$?
printf '补丁生成退出码：%s\n' "$status" >> "$prepare_log"
if grep -qx 'AES 签名：非官方' "$prepare_log"; then
    aes_unofficial=true
    ui_print '检测到非官方 AES，仍可正常安装。非官方版本不受支持，出现错误请勿反馈。'
elif grep -qx 'AES 签名：官方' "$prepare_log"; then
    ui_print 'AES：官方版本。'
else
    ui_print '无法确认 AES 是否为官方版本，不影响安装。'
fi
if [ "$status" -ne 0 ]; then
    rm -rf "$MODPATH/system" "$MODPATH/files/patch-work" "$MODPATH/client.jar" "$MODPATH/files/framework.path"
    : > "$MODPATH/skip_mount" 2>/dev/null || :
    case "$status" in
        20) fail_install 20 '模块与当前系统框架不兼容：未找到可用的 MIUI 框架或接口尚未适配。' ;;
        21) fail_install 21 '模块与当前系统 AES 不兼容：AES APK 未找到或内部结构尚未适配。' ;;
        22|126|127) fail_install 22 '无法启动组件准备环境，详细原因见诊断日志。' ;;
        23) fail_install 23 '检测到系统已更新，但旧框架叠加层仍在生效。' ;;
        24) fail_install 24 '增强组件解析或生成失败，详细原因见诊断日志。' ;;
        124) fail_install 124 '组件准备超过 300 秒，已停止安装。' ;;
        *) fail_install "$status" "组件准备未完成（退出码 $status），详细原因已记录在诊断日志。" ;;
    esac
fi

[ -f "$MODPATH/system/etc/taplus/client.jar" ] || fail_install 24 '组件生成不完整：缺少 AES 客户端。'
framework=$(cat "$MODPATH/files/framework.path" 2>/dev/null)
case "$framework" in
    /system/*) overlay_path="$MODPATH${framework}" ;;
    /system_ext/*|/product/*|/vendor/*) overlay_path="$MODPATH/system${framework}" ;;
    *) fail_install 24 '组件生成不完整：缺少有效的框架路径记录。' ;;
esac
[ -f "$overlay_path" ] || fail_install 24 '组件生成不完整：缺少修补后的框架文件。'
rm -rf "$MODPATH/files/patch-work"
[ -f "$MODPATH/client.jar" ] || fail_install 24 '组件生成不完整：缺少根目录 AES 客户端。'

/system/bin/sh "$MODPATH/service.sh" --channel || ui_print '更新渠道将在启动后同步。'

# Register the per-boot effectiveness check outside module service hooks.
status_dir=/data/adb/service.d
if [ -d "$status_dir" ]; then
    status_tmp="$status_dir/.taplus-aes-status.sh.$$"
    cp "$MODPATH/files/tools/status-check.sh" "$status_tmp" || fail_install 3 '无法安装开机状态检查脚本。'
    chmod 0755 "$status_tmp" && mv -f "$status_tmp" "$status_dir/taplus-aes-status.sh" || fail_install 3 '无法启用开机状态检查脚本。'
fi

chmod 0755 "$MODPATH/files/tools/reload.sh" || fail_install 3 '无法设置热重载脚本权限。'
if [ "$mount_mode" = manager ]; then
    rm -f "$MODPATH/skip_mount" || fail_install 3 '无法启用管理器自动挂载。'
fi
printf '挂载方式：%s\n' "$mount_mode" >> "$prepare_log"
# Preserve diagnostic history before the staged directory replaces the active one.
if [ "$MODPATH" != "$active" ]; then
    for name in patch.log media.log media.log.1 media.log.2 media.log.3; do
        previous="$active/log/$name"
        [ -f "$previous" ] || previous="$active/$name"
        [ -f "$previous" ] || continue
        if ! cp "$previous" "$MODPATH/log/$name"; then
            ui_print "无法保留历史日志：$name"
        fi
    done
fi
# KSU 先执行当前模块的软重启脚本，再启用待更新目录。首次升级需补给旧版。
hook=emulated-soft-reboot.sh
if [ "${manager%% *}" = KernelSU ] && [ "$MODPATH" = /data/adb/modules_update/taplus_modules ] &&
   [ -f "$active/files/mount.mode" ] && [ ! -e "$active/$hook" ]; then
    cp "$MODPATH/$hook" "$active/.$hook.$$" && mv "$active/.$hook.$$" "$active/$hook" ||
        fail_install 3 '无法为旧版附加模块安装软重启清理脚本。'
fi
. "$MODPATH/files/tools/mount-ns.sh"
if [ "$MODPATH" = "/data/adb/modules_update/taplus_modules" ] &&
   [ "$mount_mode" = manager ] && [ -d "$active" ] && [ ! -e "$active/disable" ] && [ ! -e "$active/remove" ] &&
   in_mount_ns 1 cmp -s "$overlay_path" "$framework"; then
    if [ "${KSU_HAS_HOT_INSTALL:-}" = true ] || [ "${MOUNTIFY_HAS_HOT_INSTALL:-}" = true ]; then
        export MODULE_HOT_INSTALL_REQUEST=true
        export MODULE_HOT_RUN_SCRIPT=files/tools/reload.sh
    else
        nohup /system/bin/sh "$MODPATH/files/tools/reload.sh" --promote </dev/null >> "$prepare_log" 2>&1 &
    fi
    ui_print '更新已准备，管理器完成安装后将尝试热安装。'
else
    ui_print '安装校验通过。请重启设备以启用模块。'
fi
