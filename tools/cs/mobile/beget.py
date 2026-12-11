"""Состояние виртуального хостинга Beget и опубликованного dpsmpx.com."""
from __future__ import annotations

import datetime as dt
import http.client
import json
import re
import ssl
from contextlib import closing
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, build_opener

from .site_access import NoRedirect

DOMAIN = 'dpsmpx.com'
API = 'https://api.beget.com/api/'
METHODS = frozenset({'site/getList', 'domain/getList'})
MAX_RESPONSE = 1024 * 1024


def api_list(method: str, login: str, password: str) -> list:
    if method not in METHODS:
        raise ValueError('Операция API Beget недоступна')
    data = urlencode({'login': login, 'passwd': password, 'output_format': 'json'}).encode('ascii')
    request = Request(API + method, data=data,
                      headers={'Accept': 'application/json', 'Content-Type': 'application/x-www-form-urlencoded'})
    try:
        with build_opener(NoRedirect()).open(request, timeout=10) as response:
            raw = response.read(MAX_RESPONSE + 1)
    except HTTPError as exc:
        if exc.code in (401, 403):
            raise ValueError('Beget отклонил API-доступ. Проверьте пароль API и ограничения по IP') from None
        raise ValueError(f'API Beget ответил HTTP {exc.code}') from None
    except (URLError, OSError, http.client.HTTPException):
        raise ValueError('Нет соединения с API Beget') from None
    if len(raw) > MAX_RESPONSE:
        raise ValueError('Ответ API Beget слишком большой')
    try:
        result = json.loads(raw)
    except (ValueError, RecursionError):
        raise ValueError('API Beget вернул неверный формат') from None
    if not isinstance(result, dict):
        raise ValueError('API Beget вернул неверный формат')
    if result.get('status') != 'success':
        if result.get('error_code') == 'AUTH_ERROR':
            raise ValueError('Beget отклонил API-доступ. Проверьте пароль API и ограничения по IP')
        raise ValueError('Beget отклонил запрос к API')
    answer = result.get('answer')
    if not isinstance(answer, dict) or answer.get('status') != 'success':
        raise ValueError('Не удалось получить данные хостинга Beget')
    rows = answer.get('result')
    if not isinstance(rows, list) or not all(isinstance(row, dict) for row in rows):
        raise ValueError('API Beget вернул неверный формат списка')
    return rows


def _domain(row: dict) -> bool:
    return str(row.get('fqdn', '')).rstrip('.').lower() == DOMAIN


def _flag(value):
    if value in (True, '1'):
        return True
    if value in (False, '0'):
        return False
    return None


def _text(value, limit=120):
    return value[:limit] if isinstance(value, str) else None


def report(profile: dict) -> dict:
    access = profile.get('beget')
    if not isinstance(access, dict):
        raise ValueError('Подключите API Beget в настройках')
    login, password = access.get('login'), access.get('password')
    if not isinstance(login, str) or not login or not isinstance(password, str) or not password:
        raise ValueError('Подключите API Beget в настройках')
    sites = api_list('site/getList', login, password)
    domains = api_list('domain/getList', login, password)
    item = next((row for row in domains if _domain(row)), None)
    domain = None
    if item is not None:
        expiry = _text(item.get('date_expire'))
        domain = {'registration': _text(item.get('registrar_status')),
                  'expires': expiry if expiry and re.fullmatch(r'\d{4}-\d{2}-\d{2}', expiry) else None,
                  'auto_renew': _flag(item.get('auto_renew'))}
    binding = None
    for site in sites:
        attached = site.get('domains')
        if isinstance(attached, list):
            match = next((row for row in attached if isinstance(row, dict) and _domain(row)), None)
            if match is not None:
                binding = {'path': _text(site.get('path'), 256), 'ssl': _flag(match.get('ssl')),
                           'php': _text(match.get('php_version'))}
                break
    return {'domain': domain, 'site': binding}


def public_report() -> dict:
    """Проверка TLS и выпуска без учётных данных. Редиректы не выполняются."""
    data = {'http': None, 'tls_expires': None, 'commit': None, 'built_at': None, 'error': None}
    with closing(http.client.HTTPSConnection(DOMAIN, timeout=8)) as connection:
        try:
            connection.connect()
            expires = connection.sock.getpeercert().get('notAfter')
            if expires:
                data['tls_expires'] = dt.datetime.fromtimestamp(ssl.cert_time_to_seconds(expires), dt.timezone.utc).isoformat()
            connection.request('HEAD', '/')
            with connection.getresponse() as response:
                data['http'] = response.status
        except ssl.SSLCertVerificationError:
            data['error'] = 'Сертификат HTTPS не прошёл проверку'
        except (OSError, http.client.HTTPException):
            data['error'] = 'Нет ответа от рабочего сайта'
        if data['http'] != 200:
            return data
        try:
            connection.request('GET', '/api/v1/index.json', headers={'Accept': 'application/json'})
            with connection.getresponse() as response:
                if response.status != 200:
                    return data
                raw = response.read(64 * 1024 + 1)
            if len(raw) > 64 * 1024:
                return data
            result = json.loads(raw)
            build = result.get('build') if isinstance(result, dict) else None
            if isinstance(build, dict):
                commit = _text(build.get('commit'))
                if commit and re.fullmatch(r'[a-f0-9]{7,64}', commit):
                    data['commit'] = commit
                    data['built_at'] = _text(build.get('built'))
        except (OSError, http.client.HTTPException, ValueError, RecursionError):
            pass
    return data
