#!/system/bin/sh
# KSU 在全局挂载命名空间执行此阶段，此时旧模块目录仍在。
mod=${0%/*}
if [ "$mod/module.prop" -ef "$mod/files/status.prop" ]; then
    umount -l "$mod/module.prop" || exit 1
fi

[ "$(cat "$mod/files/mount.mode" 2>/dev/null)" = module ] || exit 0
framework=$(cat "$mod/files/framework.path") || exit 1
case "$framework" in
    /system/*/miui-framework.jar) overlay="$mod$framework" ;;
    /system_ext/*/miui-framework.jar|/product/*/miui-framework.jar|/vendor/*/miui-framework.jar)
        overlay="$mod/system$framework" ;;
    *) exit 1 ;;
esac
# Zygote 还在使用旧框架，只分离源文件确属本模块的挂载。
if [ "$framework" -ef "$overlay" ]; then
    umount -l "$framework"
fi
