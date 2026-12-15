#!/system/bin/sh
SKIPUNZIP=0
SKIPMOUNT=false
umask 077

[ -n "${MODPATH:-}" ] || abort '未找到模块安装目录，请在模块管理器中安装。'
prepare_log="$MODPATH/log/install.log"
rm -f "$prepare_log"
fail_install() {
    message=$1
    for dir in /sdcard/Download /storage/emulated/0/Download /tmp; do
        [ -d "$dir" ] || continue
        logfile="$dir/Taplus_AES_安装日志.txt"
        if (
            printf '安装失败：%s\n' "$message"
            printf '系统指纹：%s\n' "$(getprop ro.build.fingerprint)"
            if [ -f "$prepare_log" ]; then cat "$prepare_log"; fi
        ) > "$logfile" 2>/dev/null; then
            abort "安装失败：$message（日志：$logfile）"
            return
        fi
    done
    abort "安装失败：$message"
}

[ -x /system/bin/sh ] || fail_install '找不到 /system/bin/sh'
mkdir -p "$MODPATH/log" || fail_install '无法创建日志目录'
for file in files/runtime.tar.gz files/tools/apktool.jar files/tools/media.dex files/prepare.sh post-fs-data.sh files/tools/repair.sh files/tools/check_interface.py files/tools/patch_factory.py files/tools/patch_client.py files/tools/merge_framework.py files/tools/stage-client.sh; do
    [ -f "$MODPATH/$file" ] || fail_install "安装包缺少文件：$file"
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
[ "$mount_mode" != module ] || [ -f "$MODPATH/files/tools/mount-self.sh" ] || fail_install '安装包缺少自行挂载脚本'
printf '%s\n' "$mount_mode" > "$MODPATH/files/mount.mode" || fail_install '无法保存挂载方式'
: > "$MODPATH/skip_mount" 2>/dev/null || fail_install '无法创建 skip_mount 安全标记'
rm -rf "$MODPATH/system" "$MODPATH/files/patch-work" "$MODPATH/client.jar" "$MODPATH/files/framework.path"
ui_print '正在检查系统兼容性并准备增强组件…'
{
    printf '安装时间：%s\n' "$(date '+%Y-%m-%d %H:%M:%S')"
    printf '系统指纹：%s\n' "$(getprop ro.build.fingerprint)"
} > "$prepare_log" || fail_install '无法写入安装日志'
timeout 300 unshare -m /system/bin/sh "$MODPATH/files/prepare.sh" "$MODPATH" >> "$prepare_log" 2>&1
status=$?
printf '补丁生成退出码：%s\n' "$status" >> "$prepare_log"
if [ "$status" -ne 0 ]; then
    rm -rf "$MODPATH/system" "$MODPATH/files/patch-work" "$MODPATH/client.jar" "$MODPATH/files/framework.path"
    : > "$MODPATH/skip_mount" 2>/dev/null || :
    fail_install "无法生成增强组件（错误码 $status）"
fi

[ -f "$MODPATH/system/etc/taplus/client.jar" ] || fail_install '缺少 system/etc/taplus/client.jar'
framework=$(cat "$MODPATH/files/framework.path" 2>/dev/null)
case "$framework" in
    /system/*) overlay_path="$MODPATH${framework}" ;;
    /system_ext/*|/product/*|/vendor/*) overlay_path="$MODPATH/system${framework}" ;;
    *) fail_install '补丁器未记录有效的框架路径' ;;
esac
[ -f "$overlay_path" ] || fail_install "缺少修补后的框架叠加文件：$overlay_path"
rm -rf "$MODPATH/files/patch-work"
[ -f "$MODPATH/client.jar" ] || fail_install '缺少根目录 AES 客户端'
chmod 0755 "$MODPATH/files/tools/reload.sh" || fail_install '无法启用热重载脚本'
if [ "$mount_mode" = manager ]; then
    rm -f "$MODPATH/skip_mount" || fail_install '无法启用管理器自动挂载'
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
if [ "$MODPATH" = "/data/adb/modules_update/taplus_modules" ] &&
   [ "$mount_mode" = manager ] && [ -d "$active" ] && [ ! -e "$active/disable" ] && [ ! -e "$active/remove" ] &&
   nsenter -t 1 -m -- cmp -s "$overlay_path" "$framework"; then
    if [ "${KSU_HAS_HOT_INSTALL:-}" = true ] || [ "${MOUNTIFY_HAS_HOT_INSTALL:-}" = true ]; then
        # Let the manager commit the update and report its native hot-install result.
        export MODULE_HOT_INSTALL_REQUEST=true
        export MODULE_HOT_RUN_SCRIPT=files/tools/reload.sh
    else
        nohup /system/bin/sh "$MODPATH/files/tools/reload.sh" --promote </dev/null >> "$prepare_log" 2>&1 &
    fi
    ui_print '更新已准备，管理器完成安装后将尝试热安装。'
else
    ui_print '安装校验通过。请重启设备以启用模块。'
fi
