"""Подключение SocialMediaImage через текущий OpenSSH в Termux."""
import base64
import hashlib
import json
import os
import re
import shlex
import socket
import struct
import subprocess
import sys
from pathlib import Path


TARGET = re.compile(r'(?:(?P<user>[a-zA-Z0-9_][a-zA-Z0-9_.-]*)@)?(?P<host>[a-zA-Z0-9][a-zA-Z0-9_.-]*):(?P<path>[a-zA-Z0-9_./~ -]+)')
PUBLIC = re.compile(r'ssh-ed25519 [a-zA-Z0-9+/=]{68} SocialMediaImage-[a-f0-9]{12}')
ASSIGNMENT = re.compile(r'\s*(?:export\s+)?CS_PROD_SITE_DEPLOY_TARGET\s*=(.*)')
SSH = ('ssh', '-o', 'StrictHostKeyChecking=yes', '-o', 'UpdateHostKeys=no',
       '-o', 'VerifyHostKeyDNS=no', '-o', 'ForwardAgent=no', '-o', 'ClearAllForwardings=yes',
       '-o', 'PermitLocalCommand=no', '-o', 'ControlMaster=no', '-o', 'ControlPath=none',
       '-o', 'ConnectTimeout=15')

INSTALL = '''
set -eu
case "$1" in '~/'*) set -- "$HOME/${1#??}" "$2" ;; esac
cd -- "$1"
root=$(pwd -P)
case "$root" in */public_html) ;; *) exit 2 ;; esac
umask 077
dir="$HOME/.ssh"
file="$dir/authorized_keys"
[ ! -L "$dir" ] && [ ! -L "$file" ] || exit 3
mkdir -p -- "$dir"
[ ! -e "$file" ] || [ -f "$file" ] || exit 3
if ! [ -f "$file" ] || ! grep -Fxq -- "$2" "$file"; then
    printf '\\n%s\\n' "$2" >> "$file"
fi
printf 'SMI_ROOT=%s\\n' "$root"
'''


def small_file(path, limit=256 * 1024):
    if path.is_file() and path.stat().st_size <= limit:
        return path.read_text(encoding='utf-8', errors='replace')
    return ''


def candidate_targets(home, environment):
    """Прочитать только литералы из известных мест. Профили оболочки не исполняются."""
    candidates = [environment.get('CS_PROD_SITE_DEPLOY_TARGET', '')]
    for path in (home / '.config/dpsmpx/deploy.env', home / '.bashrc', home / '.zshrc',
                 home / '.profile', home / '.zprofile'):
        for line in small_file(path).splitlines():
            match = ASSIGNMENT.fullmatch(line)
            if match:
                try:
                    words = shlex.split(match[1], comments=True)
                except ValueError:
                    continue
                if len(words) == 1:
                    candidates.append(words[0])
    for line in small_file(home / '.ssh/config').splitlines():
        if not re.match(r'^\s*Host\s+', line, re.I):
            continue
        try:
            aliases = shlex.split(line, comments=True)[1:]
        except ValueError:
            continue
        candidates.extend(f'{alias}:dpsmpx.com/public_html' for alias in aliases
                          if re.search(r'dpsmpx|beget', alias, re.I))
    return list(dict.fromkeys(value for value in candidates if valid_target(value)))


def valid_target(value):
    match = TARGET.fullmatch(value)
    if not match:
        return None
    path = match['path'].rstrip('/')
    if path.endswith('/public_html') and '..' not in path.split('/') and ('~' not in path or path.startswith('~/')):
        return match
    return None


def choose_target(home):
    candidates = candidate_targets(home, os.environ)
    if candidates:
        print('Найдены настройки SSH для сайта.')
        for i, candidate in enumerate(candidates, 1):
            print(f'{i}. {candidate}')
        value = input('Номер настройки [1] или свой адрес: ').strip() or '1'
        if value.isascii() and value.isdigit() and 1 <= int(value) <= len(candidates):
            return candidates[int(value) - 1]
        return value
    print('Сохранённый адрес не найден. Можно указать адрес действующего SSH-подключения.')
    return input('логин@сервер:путь/public_html: ').strip()


def checked_run(args):
    return subprocess.run(args, text=True, capture_output=True, check=True, timeout=160)


def known_key(host, port, config, stderr, home):
    match = re.search(r'(?m)^debug1: Server host key: (\S+) (SHA256:[a-zA-Z0-9+/]+)$', stderr)
    if not match:
        raise ValueError('Не удалось определить проверенный ключ сервера')
    key_type, fingerprint = match.groups()
    alias = config.get('hostkeyalias')
    query = alias if alias and alias != 'none' else (host if port == 22 else f'[{host}]:{port}')
    for entry in shlex.split(config.get('userknownhostsfile', '') + ' ' + config.get('globalknownhostsfile', '')):
        path = Path(entry.replace('%d', str(home))).expanduser()
        if not path.is_file():
            continue
        result = subprocess.run(['ssh-keygen', '-F', query, '-f', str(path)],
                                text=True, capture_output=True, timeout=10)
        for line in result.stdout.splitlines():
            fields = line.split()
            if len(fields) < 3 or fields[0].startswith(('#', '@')) or fields[1] != key_type:
                continue
            try:
                digest = hashlib.sha256(base64.b64decode(fields[2], validate=True)).digest()
            except ValueError:
                continue
            if 'SHA256:' + base64.b64encode(digest).decode().rstrip('=') == fingerprint:
                return f'{host if port == 22 else f"[{host}]:{port}"} {key_type} {fields[2]}'
    raise ValueError('Проверенный ключ сервера отсутствует в известных файлах known_hosts')


def enroll(home, public):
    if not PUBLIC.fullmatch(public):
        raise ValueError('Неверный открытый ключ приложения')
    match = valid_target(choose_target(home))
    if not match:
        raise ValueError('Нужен адрес логин@сервер:путь/public_html')
    destination = f'{match["user"]}@{match["host"]}' if match['user'] else match['host']
    config = dict(line.split(' ', 1) for line in checked_run([*SSH, '-G', '--', destination]).stdout.splitlines()
                  if ' ' in line)
    host, port, user = config['hostname'], int(config['port']), config['user']
    print(f'Подключение {user}@{host}:{port}. Приложение получит отдельный SSH-ключ.')
    if input('Добавить открытый ключ в authorized_keys [да/нет]? ').strip().lower() not in ('да', 'yes', 'y'):
        raise ValueError('Подключение отменено')
    mark_path = home / '.config/dpsmpx/mark.key'
    mark = small_file(mark_path, 4096).strip().lower()
    share_mark = bool(re.fullmatch(r'[a-f0-9]{64}', mark)) and input(
        'Передать приложению существующий ключ метки сайта [да/нет]? ').strip().lower() in ('да', 'yes', 'y')
    remote = 'sh -c ' + shlex.quote(INSTALL) + ' smi ' + shlex.quote(match['path']) + ' ' + shlex.quote(public)
    result = checked_run([*SSH, '-v', '--', destination, remote])
    roots = re.findall(r'(?m)^SMI_ROOT=(/[^\r\n]+/public_html)\r?$', result.stdout)
    if len(roots) != 1:
        raise ValueError('Сервер не подтвердил абсолютный путь к public_html')
    profile = {'host': host, 'port': port, 'user': user, 'root': roots[0],
               'known_hosts': known_key(host, port, config, result.stderr, home)}
    if share_mark:
        profile['mark_key'] = mark
    return profile


def reply(port, nonce, payload):
    raw = json.dumps(payload, ensure_ascii=False).encode('utf-8')
    with socket.create_connection(('127.0.0.1', port), 8) as client:
        client.sendall(nonce + struct.pack('!I', len(raw)) + raw)
        if client.recv(1) != b'\x01':
            raise OSError('Ответ приложения не получен')


def main():
    port, nonce, public = int(sys.argv[1]), bytes.fromhex(sys.argv[2]), sys.argv[3]
    if not 1 <= port <= 65535 or len(nonce) != 32:
        return
    try:
        result = enroll(Path.home(), public)
    except ValueError as error:
        result = {'error': str(error)}
    except (OSError, KeyError, EOFError, KeyboardInterrupt, subprocess.SubprocessError):
        result = {'error': 'Termux не завершил SSH. Проверьте прежний вход и путь к сайту.'}
    try:
        reply(port, nonce, result)
    except OSError:
        print('Откройте SocialMediaImage и повторите подключение.')
        return
    print(result.get('error', 'Открытый ключ добавлен. Вернитесь в SocialMediaImage для проверки SFTP.'))


if __name__ == '__main__':
    main()
