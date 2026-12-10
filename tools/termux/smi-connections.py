#!/usr/bin/env python3
"""Подготовить профиль SocialMediaImage и найти прежнюю настройку Termux."""
import argparse
import getpass
import json
import os
import re
import secrets
from pathlib import Path

HOME = Path.home()
CONFIG = HOME / '.config' / 'dpsmpx'
SSH = HOME / '.ssh'


def discover():
    candidates = [
        CONFIG / 'deploy.env', CONFIG / 'mark.key', SSH / 'config', SSH / 'known_hosts',
        HOME / '.shortcuts' / 'dpsmpx-site-deploy.sh',
    ]
    for folder in (SSH, CONFIG):
        if folder.is_dir():
            candidates.extend(path for path in folder.iterdir()
                              if re.search(r'dpsmpx|beget|id_(ed25519|rsa)', path.name, re.I))
    for path in (HOME / '.bashrc', HOME / '.zshrc', HOME / '.profile', HOME / '.zprofile'):
        if path.is_file() and path.stat().st_size <= 256 * 1024:
            if b'CS_PROD_SITE_DEPLOY_TARGET' in path.read_bytes():
                candidates.append(path)
    found = [path for path in dict.fromkeys(candidates) if path.is_file()]
    for path in found:
        print(path)
    if not found:
        print('В типовых папках ничего не найдено. Адрес SSH и логин можно посмотреть в панели Beget.')


def file_prompt(label, default=None):
    hint = f' [{default}]' if default else ''
    path = input(f'{label}{hint}: ').strip()
    if not path and default is None:
        raise ValueError(f'Укажите путь: {label}')
    return Path(path).expanduser() if path else default


def load_json(path):
    if path.stat().st_size > 2 * 1024 * 1024:
        raise ValueError('Файл подключения больше 2 МБ')
    return json.loads(path.read_text(encoding='utf-8'))


def write_private(path, data):
    raw = json.dumps(data, ensure_ascii=False, indent=2) + '\n'
    if len(raw.encode('utf-8')) > 2 * 1024 * 1024:
        raise ValueError('Выходной файл больше 2 МБ')
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, 'w', encoding='utf-8') as stream:
        stream.write(raw)
    print(path)


def site_config():
    telegram = getpass.getpass('Токен бота Telegram (Enter: подключить позже): ').strip()
    chat_id = input('Числовой chat ID Telegram: ').strip() if telegram else ''
    if telegram and (not re.fullmatch(r'[0-9]+:[A-Za-z0-9_-]+', telegram) or not re.fullmatch(r'-?[0-9]+', chat_id)):
        raise ValueError('Проверьте токен бота и числовой chat ID')
    return {'token': secrets.token_hex(32), 'telegram_bot_token': telegram, 'telegram_chat_id': chat_id}


def add_hosting(profile):
    host = input('Сервер Beget из панели (имя без логина): ').strip()
    user = input('Логин SSH: ').strip()
    port = int(input('Порт [22]: ').strip() or '22')
    root = input('Полный путь к public_html на сервере: ').strip().rstrip('/')
    if not host or not user or not 1 <= port <= 65535 or not root.startswith('/') or not root.endswith('/public_html'):
        raise ValueError('Проверьте сервер, логин, порт и абсолютный путь public_html')
    key = file_prompt('Файл SSH-ключа', SSH / 'beget_dpsmpx').read_text(encoding='utf-8')
    if 'PRIVATE KEY-----' not in key:
        raise ValueError('Укажите закрытую часть ключа, без суффикса .pub')
    known_hosts = file_prompt('Файл проверенных ключей сервера', SSH / 'known_hosts').read_text(encoding='utf-8')
    if not known_hosts.strip():
        raise ValueError('В known_hosts нет ключей сервера')
    phrase = getpass.getpass('Пароль ключа SSH (Enter: без пароля): ')
    mark = file_prompt('Ключ метки сайта', CONFIG / 'mark.key').read_text(encoding='ascii').strip().lower()
    if not re.fullmatch(r'[a-f0-9]{64}', mark):
        raise ValueError('Ключ метки должен содержать 64 шестнадцатеричных знака')
    profile['ssh'] = {'host': host, 'user': user, 'port': port, 'root': root,
                      'private_key': key, 'passphrase': phrase, 'known_hosts': known_hosts}
    profile['mark_key'] = mark


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    commands.add_parser('find', help='показать только пути к кандидатам')
    server = commands.add_parser('site-config', help='создать приватную конфигурацию Beget')
    server.add_argument('output', type=Path)
    profile_cmd = commands.add_parser('profile', help='создать профиль импорта Android')
    profile_cmd.add_argument('output', type=Path)
    profile_cmd.add_argument('--ssh', action='store_true')
    profile_cmd.add_argument('--github', action='store_true')
    profile_cmd.add_argument('--site-config', type=Path)
    profile_cmd.add_argument('--from-profile', type=Path)
    args = parser.parse_args()
    try:
        if args.command == 'find':
            discover()
        elif args.command == 'site-config':
            write_private(args.output, site_config())
        else:
            profile = load_json(args.from_profile) if args.from_profile else {'schema': 'smi-access/v1'}
            if not isinstance(profile, dict) or profile.get('schema') != 'smi-access/v1':
                raise ValueError('Укажите профиль smi-access/v1')
            if args.ssh:
                add_hosting(profile)
            if args.github:
                token = getpass.getpass('Fine-grained GitHub PAT: ').strip()
                if not token:
                    raise ValueError('Токен GitHub пуст')
                profile['github'] = {'repository': 'dpsmpx/SocialMediaImage', 'token': token}
            if args.site_config:
                token = load_json(args.site_config).get('token')
                if not isinstance(token, str) or not re.fullmatch(r'[a-f0-9]{64}', token):
                    raise ValueError('Нужен файл из команды site-config')
                profile['site'] = {'token': token}
            write_private(args.output, profile)
    except (OSError, ValueError, AttributeError) as error:
        parser.exit(2, f'Не завершено: {error}\n')


if __name__ == '__main__':
    main()
