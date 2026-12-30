#!/usr/bin/env python3
"""Package the offline patcher and its native system overlay."""
import json
import os
import pathlib
import sys
import zipfile

PACKAGES = 'https://gitlab.com/api/v4/projects/89965781/packages/generic/TaplusEnhance'
RAW = 'https://gitlab.com/FengGuan/TaplusEnhance/-/raw/main'
UPDATE_JSON_URL = os.environ.get('UPDATE_JSON_URL', f'{RAW}/update.json')

PROP = '''id=taplus_modules
name=传送门增强附加模块
version={version}
versionCode={version_code}
author=凤莞
description=为小米传送门添加布局捕获与媒体提取能力。
updateJson={update_url}
'''


def update_json(version, version_code, apk_code):
    # GitLab 发布标签使用 APK 版本代码，管理器比较的是附加模块版本代码。
    tag = f"{int(apk_code)}-{version}"
    data = {
        'version': version,
        'versionCode': int(version_code),
        'zipUrl': f'{PACKAGES}/{tag}/Taplus-AES-Magisk-v{version}.zip',
        'changelog': f'{RAW}/docs/addon-changelog.md',
    }
    return json.dumps(data, ensure_ascii=False, indent=2) + '\n'


def add_script(module, source, name):
    info = zipfile.ZipInfo(name)
    info.compress_type = zipfile.ZIP_DEFLATED
    info.external_attr = 0o100755 << 16
    module.writestr(info, source.read_bytes())


def main(runtime, apktool, dex, output, version, version_code, apk_code):
    src = pathlib.Path(__file__).resolve().parent
    output = pathlib.Path(output)
    dex_bytes = pathlib.Path(dex).read_bytes()
    if version.encode('ascii') + b'\0' not in dex_bytes:
        raise ValueError(f'附加 DEX 缺少版本 {version}，请重新构建客户端')
    pending = output.with_suffix('.zip.tmp')
    with zipfile.ZipFile(pending, 'w', zipfile.ZIP_DEFLATED) as module:
        module.writestr('module.prop', PROP.format(
            version=version, version_code=version_code, update_url=UPDATE_JSON_URL))
        for script in ('customize.sh', 'service.sh', 'post-fs-data.sh', 'uninstall.sh'):
            add_script(module, src / script, script)
        add_script(module, src / 'status-check.sh', 'files/tools/status-check.sh')
        add_script(module, src / 'mount-ns.sh', 'files/tools/mount-ns.sh')
        add_script(module, src / 'mount-self.sh', 'files/tools/mount-self.sh')
        add_script(module, src / 'stage-client.sh', 'files/tools/stage-client.sh')
        add_script(module, src / 'reload.sh', 'files/tools/reload.sh')
        add_script(module, src / 'prepare.sh', 'files/prepare.sh')
        module.writestr('files/runtime.tar.gz', pathlib.Path(runtime).read_bytes(), compress_type=zipfile.ZIP_STORED)
        module.writestr('files/tools/apktool.jar', pathlib.Path(apktool).read_bytes(), compress_type=zipfile.ZIP_STORED)
        module.writestr('files/tools/media.dex', dex_bytes)
        for name in ('repair.sh', 'check_interface.py', 'patch_factory.py', 'patch_client.py', 'merge_framework.py'):
            module.write(src / name, 'files/tools/' + name)
    with zipfile.ZipFile(pending) as module:
        bad_entry = module.testzip()
        if bad_entry is not None:
            pending.unlink()
            raise ValueError(f'安装 ZIP 校验失败：{bad_entry}')
    pending.replace(output)
    public = src.parents[1] / 'TaplusEnhance-mian'
    data = update_json(version, version_code, apk_code)
    (public / 'update-beta.json').write_text(data, encoding='utf-8')
    if 'Alpha' not in version and 'RC' not in version:
        (public / 'update.json').write_text(data, encoding='utf-8')
    print('Module package:', output)


if __name__ == '__main__':
    main(*sys.argv[1:])
