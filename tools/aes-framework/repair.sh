#!/bin/sh
# Inside the module's private build chroot.
set -eu
export PATH=/bin
export PYTHONDONTWRITEBYTECODE=1 PYTHONHOME=/
cd /work
J=/java/bin/java
P=/bin/python3
A=/tools/apktool.jar
if [ "$3" != reuse ]; then
    "$J" -Xmx700m -jar "$A" d -f -r framework.jar -o framework
    factory=framework/smali/miui/contentcatcher/InterceptorFactory.smali
    "$P" /tools/check_interface.py framework/smali/miui/contentcatcher/IInterceptor.smali
    if [ "$3" = migrate ]; then
        "$P" /tools/patch_factory.py "$factory" --migrate-installed
    else
        "$P" /tools/patch_factory.py "$factory"
    fi
    "$J" -Xmx700m -jar "$A" b --api "$1" framework -o framework-rebuilt.jar
    "$P" /tools/merge_framework.py framework.jar framework-rebuilt.jar patched-framework.jar
fi
if [ ! -f base-client.jar ]; then
    if [ "$2" = 1 ]; then
        "$J" -Xmx700m -jar "$A" d -s -r --force-manifest aes.apk -o aes-manifest
        "$P" - <<'PY'
from xml.etree import ElementTree

manifest = ElementTree.parse('aes-manifest/AndroidManifest.xml').getroot()
package = manifest.get('package')
if manifest.tag != 'manifest' or package != 'com.miui.contentcatcher':
    raise SystemExit(f'AES 候选 APK 清单包名不匹配：{package!r}')
PY
    fi
    "$J" -Xmx700m -jar "$A" d -f -r aes.apk -o aes
    "$P" /tools/patch_client.py aes/smali
    "$J" -Xmx700m -jar "$A" b --api "$1" aes -o base-client.jar
fi
"$P" - <<'PY'
import re
from zipfile import ZipFile
from pathlib import Path
if Path('aes.apk').is_file():
    with ZipFile('aes.apk') as original:
        if [entry for entry in original.namelist() if re.fullmatch(r'classes\d*\.dex', entry)] != ['classes.dex']:
            raise ValueError('Unsupported AES DEX layout')
with ZipFile('base-client.jar') as client, ZipFile('client.jar', 'w') as result:
    dex = client.read('classes.dex')
    helper = Path('/tools/media.dex').read_bytes()
    if not all(d.startswith(b'dex\n') for d in (dex, helper)):
        raise ValueError('Invalid client DEX')
    result.writestr('classes.dex', dex)
    result.writestr('classes2.dex', helper)
PY
