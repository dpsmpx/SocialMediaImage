#!/usr/bin/env python3
"""Сборка/Lint и настоящий SFTP только на loopback с одноразовыми ключами.

Linux: JDK/SDK/Python сборки приложения, openssh-server и ssh-keygen.
Ни ключи автора, ни его SSH-серверы не используются. Не запускать parallel Gradle.
"""
from __future__ import annotations

import getpass
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parents[2]


def main():
    sshd, keygen = shutil.which('sshd'), shutil.which('ssh-keygen')
    if not sshd or not keygen:
        raise SystemExit('Для SSH-теста нужны локальные sshd и ssh-keygen; установите openssh-server в среде сборки')
    with tempfile.TemporaryDirectory(prefix='smi-ssh-') as temporary:
        fixture = Path(temporary)
        for name in ('host', 'client'):
            subprocess.run([keygen, '-q', '-t', 'ed25519', '-N', '', '-f', str(fixture / name)], check=True)
        (fixture / 'authorized_keys').write_text((fixture / 'client.pub').read_text())
        with socket.socket() as reserve:
            reserve.bind(('127.0.0.1', 0))
            port = reserve.getsockname()[1]
        (fixture / 'port').write_text(str(port))
        (fixture / 'known_hosts').write_text(f'[127.0.0.1]:{port} ' + (fixture / 'host.pub').read_text())
        config = f'''Port {port}
ListenAddress 127.0.0.1
HostKey "{fixture}/host"
PidFile "{fixture}/sshd.pid"
AuthorizedKeysFile "{fixture}/authorized_keys"
StrictModes no
PasswordAuthentication no
KbdInteractiveAuthentication no
UsePAM no
AllowUsers {getpass.getuser()}
Subsystem sftp internal-sftp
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
