#!/system/bin/sh
# Publish a regular tmpfs file: no per-app bind mount is needed.
set -eu
export PATH=/system/bin:/system/xbin
nsenter -t 1 -m -- /system/bin/sh -eu -c '
    dir=/dev/taplus
    mkdir -p "$dir"
    chmod 0755 "$dir"
    chcon u:object_r:system_file:s0 "$dir"
    temp=$(mktemp "$dir/.client.XXXXXX")
    trap '\''rm -f "$temp"'\'' EXIT
    cp "$1" "$temp"
    chmod 0444 "$temp"
    chcon u:object_r:system_file:s0 "$temp"
    cmp -s "$1" "$temp"
    mv -f "$temp" "$dir/client.jar"
' sh "$1"
