#!/usr/bin/env python3
"""Детерминированный начальный проект APK без Git, ключей и профилей соединения."""
from pathlib import Path
import sys
import zipfile

root, output = map(Path, sys.argv[1:])
sys.path.insert(0, str(root))
from tools.cs.mobile.engine import SOURCE_DIRS, files, check_secret_bytes

output.mkdir(parents=True, exist_ok=True)
with zipfile.ZipFile(output / "project.zip", "w", zipfile.ZIP_DEFLATED) as z:
    for directory in SOURCE_DIRS:
        for p in files(root / directory):
            info = zipfile.ZipInfo(p.relative_to(root).as_posix(), date_time=(2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = 0o100644 << 16
            raw = p.read_bytes()
            check_secret_bytes(raw)
            z.writestr(info, raw)
with zipfile.ZipFile(output / "schemas.zip", "w", zipfile.ZIP_DEFLATED) as z:
    for p in sorted((root / "schemas").glob("*.schema.json")):
        info = zipfile.ZipInfo("schemas/" + p.name, date_time=(2026, 1, 1, 0, 0, 0))
        info.compress_type = zipfile.ZIP_DEFLATED
        z.writestr(info, p.read_bytes())

# Этот runtime создаёт APK, а не импортированный пакет сайта.
with zipfile.ZipFile(output / "termux-runtime.zip", "w", zipfile.ZIP_DEFLATED) as z:
    for p in sorted((root / "tools/cs").rglob("*.py")):
        z.write(p, p.relative_to(root).as_posix())
    z.writestr("tools/__init__.py", "")
    for p in sorted((root / "schemas").glob("*.schema.json")):
        z.write(p, p.relative_to(root).as_posix())
