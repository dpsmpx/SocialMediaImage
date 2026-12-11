"""Чтение обращений и статистики опубликованного сайта."""
from __future__ import annotations

import json
import re
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def read(base, profile, operation, filters):
    settings = profile.get('site') or {}
    token = settings.get('token', '')
    if not isinstance(token, str) or not re.fullmatch(r'[a-f0-9]{64}', token):
        raise ValueError('Импортируйте профиль с ключом чтения сайта')
    expected = urlsplit(base)
    if expected.scheme != 'https' or expected.hostname != 'dpsmpx.com':
        raise ValueError('Ключ чтения сайта используется для https://dpsmpx.com')
    params = {'op': operation}
    keys = {'inbox': ('before',), 'report': ('page', 'visitor'), 'access': ()}[operation]
    for key in keys:
        if filters.get(key):
            params[key] = filters[key]
    url = f'https://dpsmpx.com/_site/activity.php?{urlencode(params)}'
    request = Request(url, headers={'Accept': 'application/json', 'Authorization': f'Bearer {token}'})
    try:
        with build_opener(NoRedirect()).open(request, timeout=10) as response:
            if response.headers.get_content_type() != 'application/json':
                raise ValueError('Сайт вернул неожиданный формат ответа')
            raw = response.read(1024 * 1024 + 1)
    except HTTPError as exc:
        if exc.code == 401:
            raise ValueError('Сайт отклонил ключ чтения') from None
        if exc.code == 404:
            raise ValueError('На рабочем сайте ещё нет службы обращений и статистики') from None
        raise ValueError(f'Сайт вернул HTTP {exc.code}') from None
    except (URLError, OSError):
        raise ValueError('Не удалось подключиться к рабочему сайту') from None
    if len(raw) > 1024 * 1024:
        raise ValueError('Ответ сайта слишком большой')
    try:
        result = json.loads(raw)
    except (UnicodeError, ValueError):
        raise ValueError('Сайт вернул повреждённый ответ') from None
    if operation == 'access' and isinstance(result, dict) and result.get('connected') is True:
        return result
    field = 'messages' if operation == 'inbox' else 'hours' if 'page' in params else 'pages'
    if not isinstance(result, dict) or not isinstance(result.get(field), list):
        raise ValueError('Сайт вернул неожиданный формат ответа')
    return result
