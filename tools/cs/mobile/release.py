"""Замороженная и подписанная ключом метки версия; сеть выполняет Android-служба."""
from __future__ import annotations

import json
import shutil
import uuid
from pathlib import Path

from ..core.repo import Repo
from ..core.sensitive import Filter
from .engine import check_secret_bytes, copy_source, extract, files, fingerprint, manifest, now, write_json
from .termux import verify


def mark_key(profile: dict) -> bytes:
    try:
        value = bytes.fromhex(profile.get('mark_key', ''))
    except (ValueError, TypeError):
        value = b''
    if len(value) != 32:
        raise ValueError('Импортируйте существующий ключ метки в профиль подключений')
    return value


def action(studio, command: str, data: dict, profile: dict):
    key = mark_key(profile)
    if command == 'import_marked':
        pending = studio.root / ('marked-' + uuid.uuid4().hex)
        result = studio.root / ('pending-' + uuid.uuid4().hex)
        try:
            extract(Path(data['archive']), pending)
            receipt = json.loads((pending / 'receipt.json').read_text())
            if receipt.get('schema') != 'mobile-marked/v1' or not verify(receipt, key):
                raise ValueError('Подпись пакета метки не совпадает с ключом автора')
            original = studio.release(receipt['original_id'])
            info = json.loads((original / 'release.json').read_text())
            if info['mode'] != 'production' or info.get('marked') or info.get('errors') or info['validation']['errors']:
                raise ValueError('Исходный выпуск не прошёл проверки')
            if info['source'] != receipt['source'] or info['files'] != receipt['original_files'] or manifest(original / 'site') != info['files']:
                raise ValueError('Метка относится к другой исходной сборке')
            actual = manifest(pending / 'site')
            if receipt['files'] != actual or set(actual) != set(info['files']):
                raise ValueError('Помеченная сборка неполная или изменена')
            records = {f['path']: f['sha256'] for f in receipt['records']}
            if records != actual:
                raise ValueError('Реестр метки не совпадает со сборкой')
            for p in files(pending / 'site'):
                check_secret_bytes(p.read_bytes())
            hits = Filter(Repo(original / 'source')).scan_tree(pending / 'site')
            if hits:
                raise ValueError('Помеченный сайт не прошёл фильтр чувствительных данных')
            new_id = uuid.uuid4().hex
            result.mkdir()
            copy_source(original / 'source', result / 'source')
            shutil.copytree(pending / 'site', result / 'site')
            if manifest(result / 'site') != actual or fingerprint(manifest(result / 'source')) != info['source']:
                raise ValueError('Сборка изменилась при сохранении')
            info.update({'id': new_id, 'created_at': now(), 'files': actual, 'marked': True,
                         'original_id': receipt['original_id'], 'receipt': receipt, 'published_at': None})
            write_json(result / 'release.json', info)
            result.rename(studio.releases / new_id)
            return info
        finally:
            shutil.rmtree(pending, ignore_errors=True)
            shutil.rmtree(result, ignore_errors=True)
    if command == 'publish_candidate':
        folder = studio.release(data['id'])
        info = json.loads((folder / 'release.json').read_text())
        receipt = info.get('receipt', {})
        if info['mode'] != 'production' or not info.get('marked') or info.get('errors') or info['validation']['errors'] or not verify(receipt, key):
            raise ValueError('Нужна проверенная сборка с подтверждённой меткой')
        if manifest(folder / 'site') != info['files'] or fingerprint(manifest(folder / 'source')) != info['source']:
            raise ValueError('Сохранённая сборка изменилась')
        repo = Repo(folder / 'source')
        if not (repo.site().get('environments', {}).get('production', {}).get('live')):
            raise ValueError('В проекте выключена публикация production')
        if repo.destinations().get('site-production', {}).get('status') != 'active':
            raise ValueError('Адресат сайта не активен')
        from ..core.content import load_items, approval_state
        from .publications import committed
        for item in load_items(repo):
            for variant in item.variants().values():
                if variant.platform == 'website' and approval_state(variant) == 'valid':
                    canonical = item.canon(variant.m('source_version'))
                    if canonical is not None and not committed(studio, repo, canonical.path):
                        raise ValueError('Канон не подтверждён основной веткой GitHub; синхронизируйте материалы после слияния')
        # Идентификатор плана связывает согласие с точными байтами, включая метку.
        digest = fingerprint({'id': info['id'], 'files': info['files'], 'source': info['source']})
        if data.get('approval') not in (None, digest):
            raise ValueError('Вы одобрили другую сборку')
        return {'id': info['id'], 'approval': digest, 'site': str(folder / 'site'), 'files': info['files'],
                'source': info['source'], 'pages': info['pages']}
    raise ValueError('Неизвестная операция выпуска')
