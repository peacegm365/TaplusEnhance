#!/usr/bin/env python3
"""Replace only classes.dex in the matching MIUI framework archive."""
import pathlib
import sys
import zipfile

def merge(original, rebuilt, output):
    source = pathlib.Path(original)
    if source.resolve() == pathlib.Path(output).resolve():
        raise ValueError('Output must not overwrite the original framework')
    with zipfile.ZipFile(source) as old, zipfile.ZipFile(rebuilt) as new:
        if old.namelist().count('classes.dex') != 1 or new.namelist().count('classes.dex') != 1:
            raise ValueError('Expected exactly one classes.dex in each archive')
        dex = new.read('classes.dex')
        if not dex.startswith(b'dex\n'):
            raise ValueError('Rebuilt classes.dex is invalid')
        with zipfile.ZipFile(output, 'w') as result:
            result.comment = old.comment
            for entry in old.infolist():
                result.writestr(entry, dex if entry.filename == 'classes.dex' else old.read(entry))

if __name__ == '__main__':
    if len(sys.argv) != 4:
        sys.exit('usage: merge_framework.py <original.jar> <rebuilt.jar> <output.jar>')
    merge(*sys.argv[1:])
