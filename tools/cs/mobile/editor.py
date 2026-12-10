"""Локальные команды редактора, источники текущего сайта и обратимая запись (Д59)."""
from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import uuid
from dataclasses import asdict
from pathlib import Path

import yaml

from ..common import image_size, jpeg_metadata_segments
from ..core import markup, textdoc
from ..core.content import approval_state, canon_deps, find, seal_variant, variant_sha
from ..core.repo import Repo
from ..schema import errors as schema_errors, normalize
from ..site.build import SiteBuild
from ..site.presentation import MEDIA, ROUTE, SOURCE, Presentation, empty, fields, href, require, string
from .engine import check_secret_bytes, manifest, now, write_json


SOURCE_SITE = 'data/website/site.yaml'
ASSETS = 'data/provenance/assets.yaml'


class Preview(SiteBuild):
    editor_preview = True


def blocks_for(body):
    return [{'kind': block.kind, 'level': block.level, 'lines': [[asdict(span) for span in line] for line in block.lines]}
            for block in markup.parse(body)]


def source_text(blocks):
    require(isinstance(blocks, list) and len(blocks) <= 500, 'Слишком много блоков текста')
    out = []
    for block in blocks:
        fields(block, 'kind level lines', 'блок материала')
        kind, lines = block.get('kind'), block.get('lines')
        require(kind in ('para', 'heading', 'list', 'pre') and isinstance(lines, list) and 0 < len(lines) <= 80,
                'Неверный тип блока')
        require(kind == 'list' or len(lines) == 1, 'Неверное число строк в блоке')
        if kind == 'heading':
            require(block.get('level') in (2, 3), 'Выберите уровень заголовка')
        rendered = []
        for line in lines:
            require(isinstance(line, list) and len(line) <= 100, 'Слишком много фрагментов в строке')
            parts = []
            for span in line:
                fields(span, 'kind text url', 'фрагмент')
                style, value = span.get('kind'), span.get('text')
                require(isinstance(value, str) and len(value) <= 24000 and '\0' not in value, 'Слишком длинный фрагмент')
                if kind == 'pre':
                    require(style == 'text' and not re.search(r'^\s*```\s*$', value, re.M), 'Неверный блок с отступами')
                else:
                    require('\n' not in value and '\r' not in value, 'Добавьте отдельный абзац для новой строки')
                if style in ('bold', 'italic', 'code'):
                    delimiter = {'bold': '**', 'italic': '*', 'code': '`'}[style]
                    require(delimiter[0] not in value, 'Спецсимвол внутри выделенного текста')
                    value = delimiter + value + delimiter if value else ''
                elif style == 'link':
                    require(']' not in value, 'Удалите закрывающую скобку из подписи ссылки')
                    address = href(span.get('url'))
                    require(')' not in address, 'В адресе ссылки используйте %29 для закрывающей скобки')
                    value = address if value == address else f'[{value or address}]({address})'
                else:
                    require(style == 'text', 'Неизвестный формат текста')
                parts.append(value)
            rendered.append(''.join(parts))
        if kind == 'pre':
            out.append('```\n' + rendered[0] + '\n```')
        elif kind == 'list':
            out.extend(['\n'.join('- ' + item for item in rendered if item.strip())])
        elif rendered[0].strip():
            prefix = '#' * block['level'] + ' ' if kind == 'heading' else ''
            out.append(prefix + rendered[0])
    raw = '\n\n'.join(x for x in out if x)
    require(len(raw) <= 180000, 'Текст материала слишком велик')
    return raw


def encoded(data):
    return (json.dumps(data, ensure_ascii=False, indent=2) + '\n').encode()


def yaml_bytes(data, schema):
    issues = schema_errors(data, schema)
    require(not issues, '\n'.join(issues[:6]))
    return yaml.safe_dump(data, sort_keys=False, allow_unicode=True, width=100).encode()


def atomic(path, content):
    path.parent.mkdir(parents=True, exist_ok=True)
    temp = path.with_name('.editor-' + uuid.uuid4().hex)
    try:
        with temp.open('xb') as handle:
            handle.write(content)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temp, path)
    finally:
        temp.unlink(missing_ok=True)


class Editor:
    def __init__(self, studio):
        self.studio = studio
        self.repo = Repo(studio.workspace)
        self.private = studio.root / 'private'
        self.state_path = self.private / 'editor-state.json'
        self.backup = self.private / 'editor-undo'
        self.journal = self.private / 'editor-transaction'

    def editable(self, relative):
        root = self.repo.root.resolve()
        dest = self.repo.path(relative)
        require(dest.resolve().is_relative_to(root) and dest.resolve() == dest.absolute(), 'Путь выходит из проекта')
        return dest

    def revision(self):
        sources = {part: manifest(self.repo.path(part)) for part in ('content', 'data', 'website', 'assets')}
        return hashlib.sha256(encoded(sources)).hexdigest()

    def state(self):
        return json.loads(self.state_path.read_text()) if self.state_path.is_file() else {}

    def snapshot(self):
        version = uuid.uuid4().hex
        root = self.private / 'editor-previews'
        target = root / version
        builder = Preview(self.repo, 'staging', drafts=True)
        try:
            result = builder.build(target)
            from ..progress.figures import FIGURES
            users = [{k: f[k] for k in ('id', 'statement') if k in f} for f in self.repo.facts().values() if f.get('public')]
            state = {'version': version, 'revision': self.revision(), 'pages': builder.editor_pages,
                     'menu': builder.editor_menu, 'presentation': builder.presentation.data,
                     'palette': {k: {field: color['hex'] for field, color in colors.items()} for k, colors in
                                 [('dark', builder.tokens()['color']), ('light', builder.tokens().get('site_light', {}).get('color', {}))]},
                     'figures': [f'{p.stem}.{figure}' for p in sorted(self.repo.path('data/progress/datasets').glob('*.json')) for figure in FIGURES],
                     'facts': users,
                     'links': [{'id': key, 'name': link.get('platform', key), 'url': link.get('url', '')}
                               for key, link in self.repo.links().items() if link.get('url')],
                     'projects': {key: p['name'] for key, p in self.repo.projects().items()},
                     'errors': result.errors, 'warnings': result.warnings[:15], 'undo': self.backup.is_dir()}
            write_json(self.state_path, state)
        except BaseException:
            shutil.rmtree(target, ignore_errors=True)
            raise
        for folder in root.iterdir():
            if folder != target:
                shutil.rmtree(folder, ignore_errors=True)
        return state

    def _variant(self, ids):
        require(isinstance(ids, list) and len(ids) == 2 and ids[1] in ('website.ru', 'website.en'), 'Вариант сайта не найден')
        item = find(self.repo, ids[0])
        variant = item.variants().get(ids[1])
        require(variant is not None, 'Вариант сайта не найден')
        return variant

    def variant(self, ids):
        v = self._variant(ids)
        return {'ids': ids, 'title': v.m('title') or v.item.data['title'], 'summary': v.m('summary') or '',
                'blocks': blocks_for(v.doc.body), 'alts': v.m('media_alt') or [], 'media': v.m('media') or [],
                'approved': approval_state(v) == 'valid', 'sha': variant_sha(v)}

    def source(self, kind, key):
        if kind == 'home':
            return SOURCE_SITE, 'site', self.repo.site().get('home', {})
        if kind == 'ecosystem':
            require(self.repo.site().get('ecosystem'), 'На сайте нет раздела «Экосистема»')
            return SOURCE_SITE, 'site', {k: v for k, v in self.repo.site()['ecosystem'].items() if k in ('roles', 'stages')}
        if kind == 'path':
            config = self.repo.site().get('path_section') or {}
            file = config.get('data', '')
            require(re.fullmatch(r'data/website/[a-z0-9-]+\.yaml', file), 'Не найден источник раздела «Путь»')
            return file, 'path', self.repo.yaml(file)
        if kind == 'project':
            project = self.repo.projects().get(key)
            require(project is not None, 'Проект не найден')
            return project['_file'], 'project', {k: v for k, v in project.items() if k not in ('_file', 'schema', 'id', 'brand', 'repository', 'download', 'media')}
        if kind == 'fact':
            fact = self.repo.facts().get(key)
            require(fact is not None and fact.get('public'), 'Публичный факт не найден')
            return 'data/facts/facts.yaml', 'facts', {k: fact[k] for k in ('statement', 'allowed_wording', 'evidence') if k in fact}
        if kind == 'link':
            link = self.repo.links().get(key)
            require(link is not None and link.get('url'), 'Ссылка не найдена')
            return 'data/identity/links.yaml', 'links', {k: link[k] for k in ('url', 'status') if k in link}
        raise ValueError('Этот источник не редактируется')

    def source_change(self, data):
        kind, key = data['kind'], data.get('key')
        path, schema, old = self.source(kind, key)
        new = data.get('value')
        fields(new, ' '.join(old) + {'project': ' tagline status links facts former_names page description features', 'fact': ' allowed_wording evidence',
                                    'home': ' social_links contact', 'ecosystem': ' roles stages'}.get(kind, ''), 'источник')
        if kind in ('fact', 'link'):
            root = self.repo.yaml(path)
            for index, row in enumerate(root[schema]):
                if row['id'] == key:
                    if kind == 'link':
                        href(new.get('url'))
                        require(new['url'].startswith('https://'), 'Укажите HTTPS-адрес')
                    root[schema][index] = {**row, **new}
            value = root
        elif kind in ('home', 'ecosystem'):
            value = {**self.repo.site(), kind: {**self.repo.site().get(kind, {}), **new}}
            if kind == 'home':
                for ref in new.get('social_links', []):
                    require((ref if isinstance(ref, str) else ref.get('link') or ref.get('id')) in self.repo.links(), 'Ссылка не найдена')
                require(not new.get('contact') or new['contact'] in self.repo.links(), 'Контакт не найден')
        elif kind == 'project':
            value = {**self.repo.yaml(path), **new}
            require(value['id'] == key, 'Идентификатор проекта нельзя менять')
        else:
            value = new
        return {path: yaml_bytes(value, schema)}

    def image(self, token):
        require(isinstance(token, str) and re.fullmatch(r'[a-f0-9]{32}', token), 'Изображение не выбрано')
        file = self.private / 'editor-import' / token
        require(file.is_file() and 0 < file.stat().st_size <= 12 * 1024 * 1024, 'Файл отсутствует или больше 12 МБ')
        w, h, kind = image_size(file)
        require(0 < w <= 8192 and 0 < h <= 8192 and w * h <= 32000000, 'Слишком большое изображение')
        if kind == 'jpg':
            require(not jpeg_metadata_segments(file), 'Импортируйте JPEG без личных метаданных или PNG')
        data = file.read_bytes()
        name = hashlib.sha256(data).hexdigest() + '.' + kind
        return name, data

    def image_changes(self, storage, name, raw):
        path = storage + '/' + name
        registry = self.repo.yaml(ASSETS, {'schema': 'assets/v1', 'assets': []})
        if not any(row.get('path') == path for row in registry['assets']):
            number = max((int(row['id'][2:]) for row in registry['assets']), default=0) + 1
            registry['assets'].append({'id': f'A-{number:03}', 'kind': 'other', 'path': path,
                                       'sha256': name.split('.')[0], 'source': 'Загружено автором в редакторе сайта',
                                       'creator': 'подтверждено автором', 'date': now()[:10],
                                       'license': 'право размещения подтверждено автором',
                                       'rights_basis': 'выбор изображения и подтверждение права в Android',
                                       'allowed_use': ['website']})
        return {path: raw, ASSETS: yaml_bytes(registry, 'assets')}

    def article_change(self, data):
        from ..newitem import next_id
        slug = string(data.get('slug'), 80, True)
        title = string(data.get('title'), 160, True)
        objective = string(data.get('objective'), 500, True)
        lang, audience = data.get('lang'), data.get('audience')
        require(re.fullmatch(r'[a-z0-9][a-z0-9-]*', slug) and lang in ('ru', 'en'), 'Неверный адрес или язык статьи')
        require(not any(p.name.endswith('-' + slug) for p in self.repo.path('content/items').iterdir()), 'Адрес материала занят')
        iid = next_id(self.repo.path('content/items'))
        date = now()[:10]
        root = f'content/items/{iid}-{slug}'
        variant = f'website.{lang}'
        item = {'schema': 'content_item/v2', 'id': iid, 'slug': slug, 'title': title, 'type': 'article',
                'category': 'article', 'pillar': 'PROCESS', 'objective': objective, 'audiences': [audience],
                'languages': [lang], 'platforms': ['website'], 'created': date, 'state': 'IDEA',
                'brand': {'mode': 'PERSONAL', 'brands': ['author']},
                'canonical': {'lang': lang, 'current': 1, 'versions': [{'version': 1, 'file': 'canonical/v1.md', 'date': date}]},
                'history': [{'date': date, 'state': 'IDEA', 'note': 'Новая статья автора в редакторе сайта'}]}
        canonical = textdoc.TextDoc({'schema': 'canonical/v1', 'item': iid, 'version': 1, 'lang': lang, 'title': title,
                                     'date': date, 'trust': 'unverified', 'generation': {'provider': 'human'}})
        web = textdoc.TextDoc({'schema': 'variant/v1', 'item': iid, 'platform': 'website', 'lang': lang,
                               'format': 'post', 'source_version': 1, 'version': 1, 'status': 'draft',
                               'trust': 'unverified', 'title': title})
        return {f'{root}/item.yaml': yaml_bytes(item, 'content_item'), f'{root}/canonical/v1.md': canonical.dumps().encode(),
                f'{root}/variants/{variant}.md': web.dumps().encode()}

    def variant_change(self, data):
        v = self._variant(data['ids'])
        require(variant_sha(v) == data.get('sha'), 'Материал изменился, откройте его заново')
        body = v.doc.body if data.get('blocks') == blocks_for(v.doc.body) else source_text(data.get('blocks'))
        meta = dict(v.doc.meta)
        meta['title'] = string(data.get('title'), 160, True)
        meta['summary'] = string(data.get('summary', ''), 300)
        if not meta['summary']:
            meta.pop('summary', None)
        alts = data.get('alts', [])
        old_media = v.m('media') or []
        media = data.get('media', old_media)
        require(isinstance(media, list) and all(file in old_media for file in media), 'Выберите изображение в редакторе')
        changes = {}
        if data.get('imageToken'):
            name, raw = self.image(data['imageToken'])
            storage = 'assets/site-media'
            changes.update(self.image_changes(storage, name, raw))
            media = [f'{storage}/{name}', *media[1:]]
        if media or 'media' in meta:
            meta['media'] = media
        require(isinstance(alts, list) and len(alts) <= len(media), 'Описание не соответствует изображениям')
        if alts:
            meta['media_alt'] = [string(alt, 240) for alt in alts]
        else:
            meta.pop('media_alt', None)
        if body == v.doc.body and meta == v.doc.meta:
            return {}
        if body != v.doc.body and v.item.category == 'article' and v.lang == v.item.canonical_lang:
            item = v.item.data
            previous = v.item.canon(v.m('source_version'))
            require(previous is not None, 'Не найден исходный канон статьи')
            if previous.sealed:
                versions = item['canonical']['versions']
                number = max(int(version['version']) for version in versions) + 1
                relative = f'canonical/v{number}.md'
                versions.append({'version': number, 'file': relative, 'date': now()[:10], 'note': 'Правка автора в редакторе сайта'})
                item['canonical']['current'] = number
            else:
                number = previous.version
                relative = previous.path.relative_to(v.item.dir).as_posix()
            location = v.item.dir.relative_to(self.repo.root).as_posix()
            canonical = textdoc.TextDoc({**previous.doc.meta, 'version': number, 'title': meta['title'],
                                         'summary': meta.get('summary', ''), 'trust': 'unverified', 'date': now()[:10],
                                         'change_note': 'Правка автора в редакторе сайта'}, body)
            changes[f'{location}/{relative}'] = canonical.dumps().encode()
            changes[f'{location}/item.yaml'] = yaml_bytes(item, 'content_item')
            meta['source_version'] = number
        meta.update(status='draft', trust='unverified', approval=None, version=int(v.m('version') or 1) + 1)
        doc = textdoc.TextDoc(meta, body)
        issues = schema_errors(meta, 'variant')
        require(not issues, '\n'.join(issues[:5]))
        changes[v.path.relative_to(self.repo.root).as_posix()] = doc.dumps().encode()
        return changes

    def approve_variant(self, data):
        from ..adapters import adapter_class
        from ..core.validator import validate_canon, validate_variant
        from ..platform_checks import canonical_history_findings
        v = self._variant(data['ids'])
        require(data.get('sha') == variant_sha(v), 'Материал изменился, откройте его заново')
        require(v.doc.body.strip(), 'Сначала заполните текст материала')
        issues = [f.msg for f in canonical_history_findings(v.item) if f.level == 'error']
        require(not issues, '\n'.join(issues[:6]))
        changes = {}
        canonical = v.item.canon(v.m('source_version'))
        if canonical is not None and not canonical.sealed:
            issues = [f.msg for f in validate_canon(v.item, canonical) if f.level == 'error']
            require(not issues, '\n'.join(issues[:6]))
            canonical.doc.meta['trust'] = 'validated'
            raw = canonical.doc.dumps().encode()
            changes[canonical.path.relative_to(self.repo.root).as_posix()] = raw
            canonical.record.update(sha256=hashlib.sha256(raw).hexdigest(), deps=canon_deps(v.item, canonical))
            changes[(v.item.dir / 'item.yaml').relative_to(self.repo.root).as_posix()] = yaml_bytes(v.item.data, 'content_item')
        dest = next((dest for dest in self.repo.destinations().values()
                     if dest['platform'] == 'website' and dest['environment'] == 'production'), None)
        require(dest is not None, 'Не настроен адресат сайта')
        adapter = adapter_class('website')(dest, self.repo)
        issues = [f.msg for f in validate_variant(v, adapter, dest) if f.level == 'error']
        require(not issues, '\n'.join(issues[:6]))
        seal_variant(v)
        v.doc.meta.update(status='ready', trust='validated', approval={'by': 'author', 'date': now()[:10], 'sha256': variant_sha(v)})
        changes[v.path.relative_to(self.repo.root).as_posix()] = v.doc.dumps().encode()
        return changes

    def presentation_change(self, data, current):
        value = data.get('value')
        check = Presentation(self.repo)
        fields(value, 'version pages navigation palette footer approved', 'оформление')
        value.pop('approved', None)
        changes = {}
        token = data.get('imageToken')
        if token:
            page, section = data.get('path'), data.get('section')
            block = next((b for b in value.get('pages', {}).get(page, {}).get('sections', []) if b.get('id') == section), None)
            require(block is not None, 'Секция изображения не найдена')
            name, raw = self.image(token)
            block['image'] = name
            changes.update(self.image_changes(MEDIA, name, raw))
        existing = current.get('presentation') or empty()
        if {k: v for k, v in existing.items() if k != 'approved'} == value:
            return {}
        for path, page in value.get('pages', {}).items():
            require(isinstance(page, dict), 'Неверная запись страницы')
            if path in current['pages'] and current['pages'][path].get('entry') and path not in ('/', '/en/'):
                require(not any(page.get(k) for k in ('title', 'description', 'sections', 'order', 'hidden', 'created')),
                        'Редактируйте этот материал через его веб-вариант')
            if path not in current['pages']:
                require(page.get('created') or path in existing['pages'], 'Страница не найдена')
        # Новое изображение проверяется уже на копии входных данных вместе со всей сборкой.
        if not changes:
            check.validate(value)
        changes[SOURCE] = encoded(value)
        return changes

    def restore(self, folder):
        record = json.loads((folder / 'index.json').read_text())
        for name, file in record.items():
            dest = self.editable(name)
            if file is None:
                self.remove(dest)
            else:
                atomic(dest, (folder / file).read_bytes())

    def remove(self, path):
        path.unlink(missing_ok=True)
        for folder in path.relative_to(self.repo.root).parents:
            if len(folder.parts) <= 2:
                break
            try:
                self.repo.path(folder).rmdir()
            except OSError:
                break

    def recover(self):
        if self.journal.is_dir():
            # Состояние пишется последним. До него любую прерванную операцию откатываем.
            if (self.journal / 'index.json').is_file():
                self.restore(self.journal)
            shutil.rmtree(self.journal)

    def apply(self, changes, baseline):
        if not changes:
            return self.snapshot()
        self.journal.mkdir()
        prev = {}
        try:
            for i, (name, raw) in enumerate(changes.items()):
                if raw is not None:
                    check_secret_bytes(raw)
                path = self.editable(name)
                backup = f'{i}.bin' if path.is_file() else None
                if backup is not None:
                    atomic(self.journal / backup, path.read_bytes())
                prev[name] = backup
            write_json(self.journal / 'index.json', prev)
            for name, raw in changes.items():
                path = self.editable(name)
                if raw is None:
                    self.remove(path)
                else:
                    atomic(path, raw)
            self.repo.reset()
            probe = self.private / 'editor-validation'
            try:
                result = SiteBuild(self.repo, 'staging', drafts=True).build(probe)
                issues = [e for e in result.errors if e not in baseline]
                require(not issues, '\n'.join(issues[:6]))
            finally:
                shutil.rmtree(probe, ignore_errors=True)
            result = self.snapshot()
            shutil.rmtree(self.backup, ignore_errors=True)
            self.journal.rename(self.backup)
            result['undo'] = True
            return result
        except BaseException:
            self.recover()
            self.repo.reset()
            raise

    def action(self, command, data):
        self.recover()
        if command == 'editor_open':
            return self.snapshot()
        if command == 'editor_variant':
            return self.variant(data['ids'])
        if command == 'editor_source':
            return {'value': normalize(self.source(data['kind'], data.get('key'))[2])}
        current = self.state()
        require(data.get('revision') == current.get('revision') == self.revision(),
                'Рабочая копия изменилась. Обновите редактор перед сохранением.')
        if command == 'editor_save_variant':
            changes = self.variant_change(data)
        elif command == 'editor_approve_variant':
            changes = self.approve_variant(data)
        elif command == 'editor_create_article':
            changes = self.article_change(data)
        elif command == 'editor_save_source':
            changes = self.source_change(data)
        elif command == 'editor_save_presentation':
            changes = self.presentation_change(data, current)
        elif command == 'editor_approve_presentation':
            presentation = Presentation(self.repo)
            require(not current.get('errors') and presentation.active(presentation.data), 'Сначала проверьте оформление в предпросмотре')
            value = presentation.data
            value['approved'] = presentation.fingerprint(value)
            changes = {SOURCE: encoded(value)}
        elif command == 'editor_undo':
            require(self.backup.is_dir(), 'Нет сохранённого изменения для отмены')
            changes = {path: (self.backup / file).read_bytes() if file is not None else None
                       for path, file in json.loads((self.backup / 'index.json').read_text()).items()}
        else:
            raise ValueError('Неизвестная команда редактора')
        return self.apply(changes, current.get('errors', []))
