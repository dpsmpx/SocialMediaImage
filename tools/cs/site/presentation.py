"""Структурированное оформление текущих шаблонов сайта (Д59)."""
from __future__ import annotations

import dataclasses
import hashlib
import html
import json
import re
from html.parser import HTMLParser
from urllib.parse import urlsplit

from ..common import image_size

SOURCE = 'data/website/presentation.json'
MEDIA = 'website/editor-media'
ROUTE = re.compile(r'/(?:[a-z0-9][a-z0-9-]*/){0,5}')
ASSET = re.compile(r'[a-f0-9]{64}\.(?:png|jpg)')
COLORS = {'ink', 'graphite', 'line', 'mist', 'paper', 'human', 'ai', 'verified'}
BLOCK_KEY = re.compile(r'b-[a-f0-9]{12}(?:-[0-9]+)?|s-[a-f0-9]{16}')
VOID = set('area base br col embed hr img input link meta param source track wbr'.split())


def require(ok, message):
    if not ok:
        raise ValueError(message)


def fields(value, allowed, label):
    require(isinstance(value, dict) and value.keys() <= set(allowed.split()), 'Неверные поля: ' + label)
    return value


def string(value, limit, required=False):
    require(isinstance(value, str) and len(value) <= limit and '\0' not in value
            and (not required or value.strip()), f'Ожидается текст до {limit} знаков')
    return value.strip()


def href(value):
    value = string(value, 2048, True)
    require(not any(c.isspace() or c == '\\' for c in value), 'Некорректный адрес ссылки')
    parsed = urlsplit(value)
    require((value.startswith('/') and not value.startswith('//') and not parsed.netloc)
            or (parsed.scheme in {'http', 'https'} and parsed.hostname and not parsed.username and not parsed.password),
            'Укажите ссылку https:// или путь с /')
    return value


def sha(value):
    raw = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':')).encode()
    return hashlib.sha256(raw).hexdigest()


def empty():
    return {'version': 1, 'pages': {}, 'navigation': {}, 'palette': {}}


class _Top(HTMLParser):
    """Границы корневых элементов в валидных фрагментах собственного генератора."""

    def __init__(self, source):
        super().__init__(convert_charrefs=False)
        self.source = source
        self.offsets = [0] + [m.end() for m in re.finditer('\n', source)]
        self.stack = []
        self.parts = []
        self.feed(source)
        self.close()

    def _index(self):
        line, col = self.getpos()
        return self.offsets[line - 1] + col

    def handle_starttag(self, tag, attrs):
        if not self.stack:
            self.start = self._index()
            self.attrs = dict(attrs)
        if tag in VOID:
            if not self.stack:
                self._end(tag, self._index() + len(self.get_starttag_text()))
        else:
            self.stack.append(tag)

    def handle_startendtag(self, tag, attrs):
        self.handle_starttag(tag, attrs)
        if tag not in VOID:
            self.handle_endtag(tag)

    def handle_endtag(self, tag):
        if self.stack and tag == self.stack[-1]:
            self.stack.pop()
            if not self.stack:
                self._end(tag, self.source.index('>', self._index()) + 1)

    def _end(self, tag, end):
        self.parts.append((tag, self.attrs, self.start, end))


def _plain(fragment):
    return ' '.join(html.unescape(re.sub(r'<[^>]+>', ' ', fragment)).split())


def builtin_sections(main):
    parts = _Top(main).parts
    if not parts or any(main[a:b].strip() for a, b in zip([0] + [p[3] for p in parts],
                                                        [p[2] for p in parts] + [len(main)])):
        return [('b-' + sha('fragment')[:12], 'Основное содержимое', main, True)] if main else []
    groups = []
    for tag, attrs, start, end in parts:
        fragment = main[start:end]
        if groups and groups[-1][0] == 'h2' and tag not in {'h1', 'h2', 'section', 'article'}:
            groups[-1][3] += '\n' + fragment
            continue
        heading = re.search(r'<h[1-3]\b[^>]*>(.*?)</h[1-3]>', fragment, re.S)
        label = _plain(heading.group(1) if heading else fragment)[:100] or 'Секция страницы'
        identity = attrs.get('id') or attrs.get('class') or (label if tag in {'h2', 'h3'} else tag)
        protected = tag in {'h1', 'article'} or bool(re.search(r'<h1\b', fragment))
        groups.append([tag, identity, label, fragment, protected])
    result, counts = [], {}
    for tag, identity, label, fragment, protected in groups:
        key = 'b-' + sha([tag, identity])[:12]
        counts[key] = counts.get(key, 0) + 1
        current = key if counts[key] == 1 else f'{key}-{counts[key]}'
        result.append((current, label, fragment, protected))
    return result


class Presentation:
    def __init__(self, repo, env='staging'):
        self.repo = repo
        self.data = empty()
        self.errors = []
        path = repo.path(SOURCE)
        if not path.is_file():
            return
        try:
            value = json.loads(path.read_text(encoding='utf-8'))
            self.validate(value)
            if env == 'production' and self.active(value) and value.get('approved') != self.fingerprint(value):
                self.errors.append('Оформление сайта изменено: откройте редактор и подтвердите эту версию')
            else:
                self.data = value
        except (ValueError, OSError) as exc:
            self.errors.append(f'Оформление сайта: {exc}')

    @staticmethod
    def active(value):
        return any(value.get(key) for key in ('pages', 'navigation', 'palette', 'footer'))

    @staticmethod
    def media_names(value):
        return {block['image'] for page in value['pages'].values()
                for block in page.get('sections', []) if block.get('image')}

    def fingerprint(self, value):
        media = {name: hashlib.sha256(self.repo.path(MEDIA, name).read_bytes()).hexdigest()
                 for name in sorted(self.media_names(value))}
        return sha([{key: val for key, val in value.items() if key != 'approved'}, media])

    def validate(self, value):
        fields(value, 'version pages navigation palette footer approved', 'оформление')
        require(value.get('version') == 1, 'Неверная версия оформления')
        pages, nav, palette = (value.get(k) for k in ('pages', 'navigation', 'palette'))
        require(isinstance(pages, dict) and len(pages) <= 150, 'Слишком много страниц оформления')
        for path, page in pages.items():
            require(isinstance(path, str) and ROUTE.fullmatch(path), 'Укажите путь страницы вида /razdel/')
            fields(page, 'title description created menu sections order hidden', 'страница')
            require(all(isinstance(page[k], bool) for k in ('created', 'menu') if k in page), 'Неверные параметры страницы')
            if page.get('created'):
                require(path not in {'/', '/en/'} and path.split('/')[1] not in {'api', 'fonts', 'media'},
                        'Этот адрес зарезервирован сайтом')
                string(page.get('title'), 160, True)
            for k, limit in [('title', 160), ('description', 320)]:
                if k in page:
                    string(page[k], limit, bool(page.get('created') and k == 'title'))
            sections = page.get('sections', [])
            require(isinstance(sections, list) and len(sections) <= 80, 'Слишком много блоков на странице')
            ids = set()
            for block in sections:
                fields(block, 'id title text image alt button url', 'блок')
                require(isinstance(block.get('id'), str) and re.fullmatch(r's-[a-f0-9]{16}', block['id'])
                        and block['id'] not in ids, 'Неверный номер блока')
                ids.add(block['id'])
                for key, limit in [('title', 160), ('text', 12000), ('alt', 240), ('button', 100)]:
                    if key in block:
                        string(block[key], limit)
                if block.get('image'):
                    require(isinstance(block['image'], str) and ASSET.fullmatch(block['image']), 'Неверное имя изображения')
                    string(block.get('alt'), 240, True)
                    image = self.repo.path(MEDIA, block['image'])
                    require(image.is_file() and not image.is_symlink() and image.stat().st_size <= 12 * 1024 * 1024,
                            'Изображение отсутствует или слишком велико')
                    require(hashlib.sha256(image.read_bytes()).hexdigest() == image.stem, 'Изображение изменилось после импорта')
                    image_size(image)
                if block.get('button'):
                    href(block.get('url'))
            for k in ('order', 'hidden'):
                items = page.get(k, [])
                require(isinstance(items, list) and len(items) <= 150 and all(isinstance(s, str) and BLOCK_KEY.fullmatch(s) for s in items)
                        and len(set(items)) == len(items), 'Неверный порядок секций')
        fields(nav, 'ru en', 'меню')
        for items in nav.values():
            require(isinstance(items, list) and len(items) <= 150, 'Слишком много пунктов меню')
            seen = set()
            for item in items:
                fields(item, 'path label hidden', 'пункт меню')
                path = item.get('path')
                require(isinstance(path, str) and ROUTE.fullmatch(path) and path not in seen, 'Неверный адрес пункта меню')
                seen.add(path)
                string(item.get('label', ''), 60)
                require(isinstance(item.get('hidden', False), bool), 'Неверная видимость пункта')
        fields(palette, 'dark light', 'темы')
        for colors in palette.values():
            require(isinstance(colors, dict) and colors.keys() <= COLORS and all(
                isinstance(color, str) and re.fullmatch(r'#[0-9a-fA-F]{6}', color) for color in colors.values()),
                'Укажите цвета палитры')
        footer = fields(value.get('footer', {}), 'ru en', 'нижний колонтитул')
        for item in footer.values():
            fields(item, 'text label url', 'нижний колонтитул')
            string(item.get('text', ''), 240)
            if string(item.get('label', ''), 100):
                href(item.get('url'))
        if 'approved' in value:
            require(isinstance(value['approved'], str) and re.fullmatch(r'[0-9a-f]{64}', value['approved']),
                    'Неверная запись одобрения оформления')

    def order_nav(self, lang, links):
        settings = {item['path']: item for item in self.data['navigation'].get(lang, [])}
        order = {path: i for i, path in enumerate(settings)}
        placed = sorted(links, key=lambda x: order.get(x[1], len(order)))
        return [(key, path, settings.get(path, {}).get('label') or label) for key, path, label in placed
                if not settings.get(path, {}).get('hidden') or path in {'/', '/en/'}]

    def extras(self, lang):
        return [(path, page) for path, page in self.data['pages'].items() if page.get('created')
                and (path.startswith('/en/') == (lang == 'en'))]

    def footer(self, lang):
        item = self.data.get('footer', {}).get(lang, {})
        text = html.escape(item.get('text', ''))
        if item.get('label'):
            text = (text + ' ' if text else '') + f'<a href="{html.escape(item["url"])}">{html.escape(item["label"])}</a>'
        return f'<p>{text}</p>' if text else ''

    def render_block(self, block):
        e = html.escape
        result = []
        if block.get('title'):
            result.append(f'<h2>{e(block["title"])}</h2>')
        if block.get('text'):
            result.extend(f'<p>{e(line)}</p>' for line in block['text'].splitlines() if line.strip())
        if block.get('image'):
            name = block['image']
            width, height, _ = image_size(self.repo.path(MEDIA, name))
            result.append(f'<img src="/media/site/{name}" width="{width}" height="{height}" alt="{e(block["alt"])}">')
        if block.get('button'):
            result.append(f'<p><a href="{e(block["url"])}">{e(block["button"])}</a></p>')
        return '<section class="site-extra">' + ''.join(result) + '</section>'

    def compose(self, page, editor=False, content_page=False):
        values = self.data['pages'].get(page.path, {})
        if not values and not editor:
            return page, []
        # Заголовок и подводка материалов берутся из версии варианта. На главной сохраняется знак автора.
        title = '' if content_page or page.path in {'/', '/en/'} else values.get('title', '')
        desc = '' if content_page else values.get('description', '')
        main = page.main
        if title:
            main = re.sub(r'(<h1\b[^>]*>).*?(</h1>)', lambda m: m[1] + html.escape(title) + m[2], main, count=1, flags=re.S)
        catalog = builtin_sections(main)
        if not content_page:
            catalog.extend((b['id'], b.get('title') or 'Добавленная секция', self.render_block(b), False)
                           for b in values.get('sections', []))
        hidden = set(values.get('hidden', [])) if not content_page else set()
        order = {key: i for i, key in enumerate(values.get('order', []))} if not content_page else {}
        # Заголовок/герой всегда остаётся первым, материал использует собственную структуру.
        if order:
            catalog.sort(key=lambda x: -1 if x[3] else order.get(x[0], len(order)))
        chunks = []
        for key, _, part, protected in catalog:
            if key in hidden and not protected:
                continue
            chunks.append(f'<div class="smi-editor-section" data-smi-section="{key}">{part}</div>' if editor else part)
        info = [{'id': key, 'label': label, 'fixed': protected, 'hidden': key in hidden and not protected}
                for key, label, _, protected in catalog]
        ld = page.jsonld
        if title or desc:
            ld = [{**item, **({'name': title} if title and 'name' in item else {}),
                   **({'description': desc} if desc and 'description' in item else {})} for item in ld]
        return dataclasses.replace(page, title=title or page.title, description=desc or page.description,
                                   main='\n'.join(chunks), jsonld=ld), info
