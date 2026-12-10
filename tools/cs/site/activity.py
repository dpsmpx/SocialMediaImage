"""Локальные ресурсы счётчиков и формы для сборки на Beget (Д60)."""
from __future__ import annotations

import html
import json
import re
from urllib.parse import urlsplit

E = html.escape
HEADINGS = re.compile(r'<(h[1-3])(?:\s[^>]*|)>(.*?)</\1>', re.IGNORECASE | re.DOTALL)
TAGS = re.compile(r'<[^>]+>')
SCRIPT = '<script src="/_site/activity.js" defer></script>'


def contact_path(lang):
    return '/en/contact/' if lang == 'en' else '/contact/'


def contact_form(lang):
    if lang == 'en':
        legend, label, button = ('Your message is delivered to the owner in SocialMediaImage and Telegram.',
                                  'Message', 'Send message')
    else:
        legend, label, button = ('Текст обращения получит автор в SocialMediaImage и Telegram.', 'Обращение', 'Отправить')
    return (f'<p class="lead">{legend}</p><form class="site-contact" data-contact-form method="post" action="/_site/activity.php?op=contact">'
            f'<label for="site-message">{label}</label><textarea id="site-message" name="text" '
            'rows="6" minlength="8" maxlength="1800" required></textarea>'
            '<input name="fax" class="contact-extra" tabindex="-1" autocomplete="off" aria-hidden="true">'
            f'<button type="submit">{button}</button><output aria-live="polite"></output></form>')


def footer(page):
    visitors, elapsed = ('Посетители', 'Суммарное время на странице') if page.lang == 'ru' else ('Visitors', 'Total viewing time on this page')
    return (f'<p class="site-metrics" data-site-metrics="{E(page.path)}">'
            f'{visitors} <output data-visitors>—</output> · {elapsed} <output data-duration>—</output></p>')


def resources(repo, pages, config):
    address = urlsplit(repo.canonical_base())
    sections = {}
    for page in pages:
        if page.path.endswith('404.html'):
            continue
        lead = 'Перед первым заголовком' if page.lang == 'ru' else 'Before the first heading'
        labels = {'s0': lead}
        for index, (_, heading) in enumerate(HEADINGS.findall(page.main), 1):
            labels[f's{index}'] = ' '.join(html.unescape(TAGS.sub('', heading)).split())[:160]
        sections[page.path] = labels
    manifest = {'origin': f'{address.scheme}://{address.netloc}', 'analytics': config.get('analytics', False),
                'contact': config.get('contact', False), 'pages': sections}
    for name in ('activity.php', 'activity.js'):
        yield f'/_site/{name}', repo.path('website', 'activity', name).read_bytes()
    yield '/_site/pages.json', json.dumps(manifest, ensure_ascii=False, sort_keys=True)
    yield '/_site/.htaccess', ('<IfModule mod_setenvif.c>\n  SetEnvIfNoCase Authorization "^(.+)$" HTTP_AUTHORIZATION=$1\n</IfModule>\n'
                              '<IfModule mod_headers.c>\n  Header always set X-Robots-Tag "noindex"\n</IfModule>\n')
