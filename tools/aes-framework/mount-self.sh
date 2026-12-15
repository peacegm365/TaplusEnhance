#!/system/bin/sh
# Called before Zygote starts. Leave the stock framework in place on failure.
set -eu
mod=$1
framework=$2
expected=$3
case "$framework" in
    /system/*/miui-framework.jar) overlay="$mod$framework" ;;
    /system_ext/*/miui-framework.jar|/product/*/miui-framework.jar|/vendor/*/miui-framework.jar)
        overlay="$mod/system$framework" ;;
    *) exit 1 ;;
esac
[ -n "$expected" ] && [ "$(sha256sum < "$overlay" | cut -d ' ' -f1)" = "$expected" ]
chcon u:object_r:system_file:s0 "$overlay"
cmp -s "$mod/client.jar" "$mod/system/etc/taplus/client.jar"
/system/bin/sh "$mod/files/tools/stage-client.sh" "$mod/client.jar"
nsenter -t 1 -m -- mount -o bind "$overlay" "$framework"
printf '%s\n' '附加模块自行挂载：已提供框架及客户端'
