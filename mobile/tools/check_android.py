#!/usr/bin/env python3
"""Сборка/Lint и настоящий SFTP только на loopback с одноразовыми ключами.

Linux: JDK/SDK/Python сборки приложения, openssh-server и ssh-keygen.
Ни ключи автора, ни его SSH-серверы не используются. Не запускать parallel Gradle.
"""
from __future__ import annotations

import getpass
import importlib.util
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile
import time
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]


def check_termux(fixture: Path, port: int, ssh_home: Path):
    """Запустить тот же сценарий, что в Termux, против локального OpenSSH."""
    spec = importlib.util.spec_from_file_location('smi_enroll', ROOT / 'tools/termux/smi-enroll.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    root = fixture / 'termux-site/public_html'
    root.mkdir(parents=True)
    local = fixture / 'termux-home'
    local.mkdir()
    settings = local / '.config/dpsmpx'
    settings.mkdir(parents=True)
    target = f'smi-fixture:{root}'
    (settings / 'deploy.env').write_text(f"export CS_PROD_SITE_DEPLOY_TARGET='{target}'\n")
    (local / '.bashrc').write_text("export CS_PROD_SITE_DEPLOY_TARGET=$(exit 48)\n")
    (local / '.ssh').mkdir()
    (local / '.ssh/config').write_text('Host beget-test *.beget.example\n  User fixture\n')
    config = local / 'ssh.config'
    config.write_text(f'''Host smi-fixture
  HostName 127.0.0.1
  Port {port}
  User {getpass.getuser()}
  IdentityFile "{fixture}/client"
  IdentitiesOnly yes
  UserKnownHostsFile "{fixture}/known_hosts"
''')
    commands = (*module.SSH, '-F', str(config))
    blob = (fixture / 'termux-device.pub').read_text().split()[1]
    key = f'ssh-ed25519 {blob} SocialMediaImage-0123456789ab'
    authorized = ssh_home / '.ssh/authorized_keys'
    initial = authorized.read_text()
    assert module.candidate_targets(local, {}) == [target, 'beget-test:dpsmpx.com/public_html']
    for _ in range(2):
        with patch.object(module, 'SSH', commands), patch('builtins.input', side_effect=['1', 'да']):
            result = module.enroll(local, key)
        assert result['root'] == str(root)
        assert result['host'] == '127.0.0.1' and result['port'] == port
        assert result['known_hosts'].split()[2] == (fixture / 'host.pub').read_text().split()[1]
    assert authorized.read_text().startswith(initial)
    assert authorized.read_text().splitlines().count(key) == 1
    subprocess.run([*module.SSH, '-p', str(port), '-i', str(fixture / 'termux-device'), '-o', 'IdentitiesOnly=yes',
                    '-o', f'UserKnownHostsFile={fixture}/known_hosts', '127.0.0.1', 'true'],
                   check=True, timeout=15, capture_output=True)
    print('Termux: обнаружение профиля, регистрация отдельного ключа и повторная проверка OpenSSH пройдены.')


def main():
    sshd, keygen = shutil.which('sshd'), shutil.which('ssh-keygen')
    if not sshd or not keygen:
        raise SystemExit('Для SSH-теста нужны локальные sshd и ssh-keygen; установите openssh-server в среде сборки')
    with tempfile.TemporaryDirectory(prefix='smi-ssh-') as temporary:
        fixture = Path(temporary)
        for name in ('host', 'client', 'termux-device'):
            subprocess.run([keygen, '-q', '-t', 'ed25519', '-N', '', '-f', str(fixture / name)], check=True)
        ssh_home = fixture / 'ssh-home'
        (ssh_home / '.ssh').mkdir(parents=True)
        (ssh_home / '.ssh/authorized_keys').write_text((fixture / 'client.pub').read_text())
        with socket.socket() as reserve:
            reserve.bind(('127.0.0.1', 0))
            port = reserve.getsockname()[1]
        (fixture / 'port').write_text(str(port))
        (fixture / 'known_hosts').write_text(f'[127.0.0.1]:{port} ' + (fixture / 'host.pub').read_text())
        config = f'''Port {port}
ListenAddress 127.0.0.1
HostKey "{fixture}/host"
PidFile "{fixture}/sshd.pid"
AuthorizedKeysFile "{ssh_home}/.ssh/authorized_keys"
SetEnv HOME={ssh_home}
StrictModes no
PasswordAuthentication no
KbdInteractiveAuthentication no
UsePAM no
AllowUsers {getpass.getuser()}
Subsystem sftp internal-sftp -d "{ssh_home}"
LogLevel ERROR
'''
        (fixture / 'sshd_config').write_text(config)
        with (fixture / 'sshd.log').open('ab') as log:
            server = subprocess.Popen([sshd, '-D', '-f', str(fixture / 'sshd_config')], stdout=log, stderr=log)
            try:
                for _ in range(50):
                    if server.poll() is not None:
                        raise RuntimeError('Не удалось поднять loopback SSH-фикстуру: ' + (fixture / 'sshd.log').read_text()[-1000:])
                    try:
                        with socket.create_connection(('127.0.0.1', port), timeout=.2):
                            break
                    except OSError:
                        time.sleep(.1)
                else:
                    raise RuntimeError('Loopback SSH не запустился')
                check_termux(fixture, port, ssh_home)
                environment = dict(os.environ, SMI_SFTP_FIXTURE=str(fixture))
                result = subprocess.run([str(ROOT / 'gradlew'), ':app:assembleDebug', ':app:testDebugUnitTest', ':app:lintDebug'],
                                        cwd=ROOT, env=environment)
                raise SystemExit(result.returncode)
            finally:
                server.terminate()
                try:
                    server.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    server.kill(); server.wait()


if __name__ == '__main__':
    main()
