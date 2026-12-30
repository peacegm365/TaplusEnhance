#!/bin/sh
# Inside the module's private build chroot.
set -eu
export PATH=/bin
export PYTHONDONTWRITEBYTECODE=1 PYTHONHOME=/
cd /work
J=/java/bin/java
P=/bin/python3
A=/tools/apktool.jar
apktool() {
    step=$1
    shift
    if ! "$J" -Xmx700m -jar "$A" "$@" > apktool.log 2>&1; then
        printf 'Apktool 失败：%s\n' "$step" >&2
        while IFS= read -r line || [ -n "$line" ]; do
            case "$line" in 'I: '*) ;; *) printf '%s\n' "$line" >&2 ;; esac
        done < apktool.log
        exit 24
    fi
}
if [ "$3" != reuse ]; then
    apktool '解码框架' d -f -r framework.jar -o framework
    factory=framework/smali/miui/contentcatcher/InterceptorFactory.smali
    "$P" /tools/check_interface.py framework/smali/miui/contentcatcher/IInterceptor.smali
    if [ "$3" = migrate ]; then
        "$P" /tools/patch_factory.py "$factory" --migrate-installed
    else
        "$P" /tools/patch_factory.py "$factory"
    fi
    apktool '重组框架' b --api "$1" framework -o framework-rebuilt.jar
    "$P" /tools/merge_framework.py framework.jar framework-rebuilt.jar patched-framework.jar || exit 24
fi
if [ ! -f base-client.jar ]; then
    if [ "$2" = 1 ]; then
        apktool '读取 AES 清单' d -s -r --force-manifest aes.apk -o aes-manifest
        "$P" - <<'PY'
from xml.etree import ElementTree

manifest = ElementTree.parse('aes-manifest/AndroidManifest.xml').getroot()
package = manifest.get('package')
if manifest.tag != 'manifest' or package != 'com.miui.contentcatcher':
    print(f'AES 候选 APK 清单包名不匹配：{package!r}')
    raise SystemExit(21)
PY
    fi
    "$P" - <<'PY'
import re
from zipfile import ZipFile

with ZipFile('aes.apk') as original:
    if [entry for entry in original.namelist() if re.fullmatch(r'classes\d*\.dex', entry)] != ['classes.dex']:
        print('Unsupported AES DEX layout')
        raise SystemExit(21)
PY
    apktool '解码 AES' d -f -r aes.apk -o aes
    "$P" /tools/patch_client.py aes/smali "${4:-false}"
    apktool '重组 AES' b --api "$1" aes -o base-client.jar
fi
"$P" - <<'PY'
from pathlib import Path
from struct import pack, unpack
from zipfile import ZipFile, ZipInfo, ZIP_STORED

def write_dex(archive, entry, data):
    entry.compress_type = ZIP_STORED
    # ART maps DEX directly only at a 4-byte aligned local data offset.
    offset = archive.fp.tell() + 30 + len(entry.filename) + len(entry.extra)
    if offset % 4:
        padding = -(offset + 6) % 4
        entry.extra += pack('<HHH', 0xd935, 2 + padding, 4) + bytes(padding)
    archive.writestr(entry, data)

def needs_alignment(archive, entry):
    archive.fp.seek(entry.header_offset + 26)
    name, extra = unpack('<HH', archive.fp.read(4))
    return entry.compress_type != ZIP_STORED or (entry.header_offset + 30 + name + extra) % 4

# Older cached overlays must be fixed without rebuilding or changing their DEX.
framework = Path('patched-framework.jar')
with ZipFile(framework) as source:
    dexes = {name for name in source.namelist() if name.startswith('classes') and name.endswith('.dex')}
    if any(needs_alignment(source, source.getinfo(name)) for name in dexes):
        with ZipFile('aligned.jar', 'w') as result:
            result.comment = source.comment
            for entry in source.infolist():
                data = source.read(entry)
                if entry.filename in dexes:
                    write_dex(result, entry, data)
                else:
                    result.writestr(entry, data)
        Path('aligned.jar').replace(framework)

with ZipFile('base-client.jar') as client, ZipFile('client.jar', 'w') as result:
    dex = client.read('classes.dex')
    helper = Path('/tools/media.dex').read_bytes()
    if not all(d.startswith(b'dex\n') for d in (dex, helper)):
        print('Invalid client DEX')
        raise SystemExit(24)
    write_dex(result, ZipInfo('classes.dex'), dex)
    write_dex(result, ZipInfo('classes2.dex'), helper)
PY
