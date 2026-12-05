#!/usr/bin/env python3
"""Compile the editable rule catalog into the bundled SQLite database."""
import json
import sqlite3
from pathlib import Path

root = Path(__file__).resolve().parents[1]
catalog = json.loads((root / 'rules/copy-direct.json').read_text(encoding='utf-8'))
assert catalog['schemaVersion'] == 1
out = root / 'app/src/main/resources/copy_direct/rules.db'
tmp = out.with_suffix('.tmp')
tmp.unlink(missing_ok=True)
try:
    with sqlite3.connect(tmp) as db:
        db.executescript('''
            PRAGMA user_version = 1;
            PRAGMA foreign_keys = ON;
            CREATE TABLE section (
                position INTEGER PRIMARY KEY, key TEXT NOT NULL UNIQUE, title TEXT NOT NULL,
                summary TEXT NOT NULL, presentation TEXT NOT NULL CHECK (presentation IN ('page','switch'))
            );
            CREATE TABLE rule (
                position INTEGER PRIMARY KEY, section_key TEXT NOT NULL REFERENCES section(key),
                switch_key TEXT NOT NULL, name TEXT NOT NULL, package_name TEXT NOT NULL,
                placement TEXT NOT NULL CHECK (placement IN ('section','secondary')), payload TEXT NOT NULL
            );
        ''')
        for i, row in enumerate(catalog['sections']):
            db.execute('INSERT INTO section VALUES (?,?,?,?,?)', (i, *(row[k] for k in ('key','title','summary','presentation'))))
        for i, row in enumerate(catalog['rules']):
            assert row['triggers'] and all(isinstance(p, str) and p for p in row['triggers']), row['name']
            fields = ('category','key','name','pkg','placement')
            db.execute('INSERT INTO rule VALUES (?,?,?,?,?,?,?)', (i, *(row[k] for k in fields),
                json.dumps({k: v for k, v in row.items() if k not in fields}, ensure_ascii=False)))
    tmp.replace(out)
finally:
    tmp.unlink(missing_ok=True)
print(f"{len(catalog['sections'])} sections, {len(catalog['rules'])} rules → {out.name}")
