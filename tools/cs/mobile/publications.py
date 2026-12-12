"""Материалы Android используют существующие адаптеры, одобрения и журнал (Д12/Д33)."""
from __future__ import annotations

import dataclasses
import json
import os
import urllib.parse
import uuid
import zipfile

from ..core import textdoc
from ..core.content import approval_state, find, seal_canon, seal_variant, save_item, stale_reasons, variant_sha
from ..core.credentials import EnvCredentialStore
from ..core.engine import Publisher, Target
from ..core.ledger import Ledger
from ..core.repo import Repo
from ..core.validator import validate_canon, validate_variant
from ..adapters import adapter_class
from .engine import check_secret_bytes, now, fingerprint
from .github import blob_sha

PLATFORM_HOSTS = {'telegram': {'t.me'}, 'vk': {'vk.com', 'vk.ru'}, 'youtube': {'www.youtube.com', 'youtube.com', 'youtu.be'},
                  'discord': {'discord.com'}, 'github': {'github.com'}, 'tiktok': {'www.tiktok.com', 'tiktok.com'}}


def committed(studio, repo, path) -> bool:
    base = studio.root / 'private/github-base.json'
    if not base.is_file() or not path.is_file():
        return False
    remote = json.loads(base.read_text())
    # Только срез main/default branch, прочитанный службой, а не утверждение из импортированного ZIP.
    name = path.relative_to(repo.root).as_posix()
    return remote.get('files', {}).get(name) == blob_sha(path.read_bytes())


class ConnectedRepo(Repo):
    def __init__(self, root, access):
        super().__init__(root)
        self.access = access or {}

    def destinations(self):
        import copy
        result = copy.deepcopy(super().destinations())
        for name, values in (self.access.get('destinations') or {}).items():
            if name not in result or not isinstance(values, dict):
                continue
            for field in ('target', 'account', 'status'):
                if field in values:
                    result[name][field] = copy.deepcopy(values[field])
        return result


def action(studio, command, data, access=None, lifetime=None):
    repo = ConnectedRepo(studio.workspace, access)
    if command == 'publications':
        return [{'id': p.id, 'state': p.state, 'item': p.first['item'], 'variant': p.first['variant'],
                 'destination': p.first['destination'], **p.remote} for p in Ledger(repo, 'production').publications().values()]
    if command == 'reconcile_post':
        prior = Ledger(repo, 'production').publications().get(data['publication'])
        if prior is None or prior.state not in {'PUBLISHING', 'UNKNOWN'}:
            raise ValueError('Эта публикация не требует сверки')
        url = data.get('url', '')
        if data.get('exists'):
            parsed = urllib.parse.urlsplit(url)
            if parsed.scheme != 'https' or parsed.hostname not in PLATFORM_HOSTS.get(prior.first['platform'], set()) or parsed.username or parsed.password or not parsed.path.strip('/'):
                raise ValueError('Укажите HTTPS-ссылку на найденную публикацию выбранной площадки')
        return dataclasses.asdict(Publisher(repo, 'production').reconcile(prior.id, bool(data.get('exists')), url or None))
    item = find(repo, data['item'])
    variant = item.variants().get(data['variant'])
    if variant is None:
        raise ValueError('Вариант не найден')
    sha = variant_sha(variant)
    dests = [d for d in repo.destinations().values() if d['platform'] == variant.platform and d['environment'] == 'production']
    dest = next((d for d in dests if d['id'] == data.get('destination')), dests[0] if len(dests) == 1 else None)
    if dest is None:
        raise ValueError('Выберите явный адресат из настроек проекта')
    adapter = adapter_class(variant.platform)(dest, repo)
    payload = adapter.render(variant)
    findings = validate_variant(variant, adapter)
    from ..platform_checks import canonical_check, canonical_history_findings
    history = canonical_check(repo, item_id=item.id)
    history_findings = canonical_history_findings(item)
    findings += history_findings
    if command == 'post_detail':
        return {'item': item.id, 'item_title': item.data.get('title') or item.id, 'variant': variant.id,
                'lang': variant.lang, 'sha': sha, 'text': payload.text, 'title': payload.title,
                'platform': variant.platform, 'destination': dest['id'], 'target': dest.get('target'),
                'account': dest.get('account'), 'destination_sha': fingerprint(dest), 'automated': getattr(adapter, 'automated', True),
                'approval': approval_state(variant), 'status': variant.m('status'),
                'media': [{'name': m.path.name, 'bytes': m.size, 'sha256': m.sha256} for m in payload.media],
                'errors': list(dict.fromkeys([f.msg for f in findings if f.level == 'error'] + history.errors)), 'stale': stale_reasons(variant)}
    if data.get('sha') != sha:
        raise ValueError('Материал изменился после просмотра; откройте актуальную версию')
    if command == 'prepare_variant':
        canonical = item.canon(variant.m('source_version'))
        if canonical is not None and not canonical.sealed:
            errors = [f.msg for f in validate_canon(item, canonical) if f.level == 'error']
            errors.extend(f.msg for f in history_findings)
            from ..schema import errors as schema_errors
            errors.extend(schema_errors(item.data, 'content_item'))
            if errors:
                raise ValueError('Канон не прошёл проверку: ' + '; '.join(errors[:3]))
            canonical.doc.meta['trust'] = 'validated'
            textdoc.save(canonical.doc, canonical.path)
            seal_canon(item, canonical)
            save_item(item)
            findings = validate_variant(variant, adapter)
    errors = [f.msg for f in findings if f.level == 'error']
    if command != 'prepare_variant':
        errors += history.errors
    if errors:
        raise ValueError('Материал не прошёл проверку: ' + '; '.join(errors[:3]))
    if command == 'prepare_variant':
        if approval_state(variant) != 'valid':
            invalid = approval_state(variant) == 'invalid'
            seal_variant(variant)
            variant.doc.meta.update({'trust': 'validated', 'status': 'ready'})
            if invalid:
                variant.doc.meta['approval'] = None
                variant.doc.meta['version'] = int(variant.m('version') or 1) + 1
            textdoc.save(variant.doc, variant.path)
        return {'prepared': True}
    if command == 'approve_variant':
        if history.errors:
            raise ValueError('История материала не прошла проверку: ' + '; '.join(history.errors[:2]))
        if stale_reasons(variant) or variant.m('status') != 'ready':
            raise ValueError('Сначала проверьте и зафиксируйте вариант; устаревшее не одобряется')
        variant.doc.meta['approval'] = {'by': 'author', 'date': now()[:10], 'sha256': sha}
        textdoc.save(variant.doc, variant.path)
        return {'approved': sha}
    if approval_state(variant) != 'valid' or stale_reasons(variant):
        raise ValueError('Нужно действующее одобрение автора именно этой версии')
    if command == 'export_post':
        target = studio.exports / ('post-' + uuid.uuid4().hex + '.zip')
        temp = target.with_suffix('.part')
        try:
            with zipfile.ZipFile(temp, 'w', zipfile.ZIP_DEFLATED) as archive:
                check_secret_bytes(payload.text.encode())
                archive.writestr('text.txt', payload.text)
                archive.writestr('publication.json', json.dumps({'item': item.id, 'variant': variant.id, 'sha256': sha,
                    'platform': variant.platform, 'destination': dest['id'], 'title': payload.title, 'link': payload.link,
                    'media': [{'file': f'{i}-{m.path.name}', 'sha256': m.sha256} for i, m in enumerate(payload.media)]}, ensure_ascii=False, indent=2))
                for i, media in enumerate(payload.media):
                    raw = media.path.read_bytes()
                    check_secret_bytes(raw)
                    archive.writestr('media/' + str(i) + '-' + media.path.name, raw)
            os.replace(temp, target)
        finally:
            temp.unlink(missing_ok=True)
        return {'file': str(target), 'name': target.name}
    credentials = EnvCredentialStore((access or {}).get('credentials', {}))
    def factory(platform, destination):
        cls = adapter_class(platform)
        if platform != 'telegram' or lifetime is None:
            return cls(destination, repo, credentials)
        from ..adapters.telegram import urllib_transport
        from ..core.errors import PublishError
        def transport(method, params, media=None):
            if not lifetime.get():
                raise PublishError('AUTH_EXPIRED', 'Служба остановлена; войдите снова')
            token = credentials.get(destination.get('credential_ref'))
            if not token:
                raise PublishError('AUTH_EXPIRED', 'Нет доступа к выбранному адресату')
            return urllib_transport(token.reveal())(method, params, media)
        return cls(destination, repo, credentials, transport=transport)
    publisher = Publisher(repo, adapter_factory=factory, mode='production', credentials=EnvCredentialStore((access or {}).get('credentials', {})),
                          canonical_in_git=lambda r, p: committed(studio, r, p))
    target = Target(item.id, variant.id, dest['id'])
    if command == 'record_manual':
        url = data.get('url', '')
        parsed = urllib.parse.urlsplit(url)
        if parsed.scheme != 'https' or parsed.hostname not in PLATFORM_HOSTS.get(variant.platform, set()) or parsed.username or parsed.password or not parsed.path.strip('/'):
            raise ValueError('Нужен HTTPS-адрес опубликованного материала на выбранной площадке')
        result = publisher.record_manual(target, url)
    elif command == 'publish_post':
        if data.get('destination_sha') != fingerprint(dest):
            raise ValueError('Подключение адресата изменилось; просмотрите публикацию снова')
        if lifetime is not None and not lifetime.get():
            raise ValueError('Служба остановлена; войдите снова')
        result = publisher.run(target)
    else:
        raise ValueError('Неизвестная операция с публикацией')
    return dataclasses.asdict(result)
