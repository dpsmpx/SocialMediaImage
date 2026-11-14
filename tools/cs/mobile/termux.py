"""Только тяжёлая метка изображений: существующий mark_build в Termux (Д41/Д56)."""
from __future__ import annotations

import hashlib
import hmac
import json
import shutil
import tempfile
import zipfile
from pathlib import Path

from .engine import digest, files, fingerprint, manifest, now, write_json
from ..mark.key import load, fingerprint as key_id
from ..mark.release import mark_build


def canonical(value: dict) -> bytes:
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':')).encode()


def sign(value: dict, key: bytes) -> str:
    return hmac.new(key, b'smi-marked-release-v1\0' + canonical(value), hashlib.sha256).hexdigest()


def verify(receipt: dict, key: bytes) -> bool:
    data = dict(receipt)
    signature = data.pop('signature', '')
    return isinstance(signature, str) and hmac.compare_digest(signature, sign(data, key))


def prepare(folder: Path, key_path: Path | None = None) -> Path:
    folder = folder.resolve()
    info = json.loads((folder / 'release.json').read_text())
    if info.get('mode') != 'production' or info.get('errors') or info.get('validation', {}).get('errors'):
        raise ValueError('Нужна проверенная production-сборка')
    if manifest(folder / 'site') != info['files'] or fingerprint(manifest(folder / 'source')) != info['source']:
        raise ValueError('Сборка изменилась после экспорта')
    key = load(key_path)
    if key is None:
        raise ValueError('Ключ метки не найден; используйте существующий ключ автора или mark init')
    with tempfile.TemporaryDirectory(prefix='smi-mark-') as temporary:
        work = Path(temporary)
        site = work / 'site'
        shutil.copytree(folder / 'site', site)
        records = mark_build(site, key, info.get('objects'))
        receipt = {'schema': 'mobile-marked/v1', 'original_id': info['id'], 'source': info['source'],
                   'original_files': info['files'], 'files': manifest(site), 'records': records,
                   'key_id': key_id(key), 'created_at': now()}
        receipt['signature'] = sign(receipt, key)
        target = folder / ('marked-' + info['id'] + '.zip')
        pending = target.with_suffix('.part')
        try:
            with zipfile.ZipFile(pending, 'w', zipfile.ZIP_DEFLATED) as archive:
                archive.writestr('receipt.json', json.dumps(receipt, ensure_ascii=False, indent=2))
                for path in files(site):
                    archive.write(path, 'site/' + path.relative_to(site).as_posix())
            pending.replace(target)
        finally:
            pending.unlink(missing_ok=True)
    return target


def main(folder: Path):
    path = input('Путь к существующему ключу метки (Enter: ~/.config/dpsmpx/mark.key): ').strip()
    result = prepare(folder, Path(path).expanduser() if path else None)
    print('Готово:', result)
    print('Импортируйте marked ZIP в приложение; выкладка запускается отдельно после просмотра и подтверждения.')


def collect_workflow(folder: Path):
    import datetime as dt
    import yaml
    from ..progress.collect import collect
    source = folder / 'source'
    scope = yaml.safe_load((source / 'data/progress/scope.yaml').read_text())
    root = Path(input('Каталог с полными Git-клонами репозиториев: ').strip()).expanduser().resolve()
    start = dt.date.fromisoformat(input('Начало периода YYYY-MM-DD: ').strip())
    end = dt.date.fromisoformat(input('Конец периода YYYY-MM-DD: ').strip())
    if not root.is_dir() or start > end or (end - start).days > 366:
        raise ValueError('Проверьте каталог и период (до 366 дней)')
    dataset = collect(scope, root, start, end)
    target = source / 'data/progress/datasets' / (dataset['id'] + '.json')
    if target.exists():
        raise ValueError('Такой исторический набор уже есть; он не перезаписывается')
    write_json(target, dataset)
    out = folder / 'updated-sources.zip'
    with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as archive:
        for name in ('source', 'site'):
            for path in files(folder / name):
                from .engine import check_secret_bytes
                check_secret_bytes(path.read_bytes())
                archive.write(path, path.relative_to(folder).as_posix())
        archive.writestr('package.json', json.dumps({'schema': 'mobile-package/v1', 'updated_sources': True, 'created_at': now()}))
    print('Импортируйте пакет в приложение и выполните проверку:', out)
    print('Это измерения истории по существующей методике; FACT и одобрения автоматически не изменены.')
