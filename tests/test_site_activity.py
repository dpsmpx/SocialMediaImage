"""Интеграция сборки Beget, PHP, SQLite и закрытых отчётов."""
import json
import hashlib
import os
import secrets
import shutil
import socket
import subprocess
import tempfile
import time
import unittest
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen

from tools.cs.core.repo import Repo
from tools.cs.site.build import build


class SiteActivity(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        php = os.environ.get('SMI_TEST_PHP') or shutil.which('php')
        if not php or subprocess.run([php, '-r', 'exit(extension_loaded("pdo_sqlite") ? 0 : 1);'],
                                     capture_output=True).returncode:
            raise unittest.SkipTest('нужен PHP с pdo_sqlite')
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        directory = Path(tmp.name)
        public = directory / 'public_html'
        cls.state = directory / '.smi-state'
        cls.state.mkdir()
        cls.token = secrets.token_hex(32)
        (cls.state / 'config.json').write_text(json.dumps({'token': cls.token}), encoding='utf-8')
        report = build(Repo(), 'production', public)
        if report.errors:
            raise AssertionError(report.errors)
        contact_html = (public / 'contact/index.html').read_text(encoding='utf-8')
        assert 'src="/_site/activity.js"' in contact_html and 'data-contact-form' in contact_html
        assert "script-src 'self'" in (public / '.htaccess').read_text(encoding='utf-8')
        with socket.socket() as sock:
            sock.bind(('127.0.0.1', 0))
            port = sock.getsockname()[1]
        cls.origin = f'http://127.0.0.1:{port}'
        manifest_path = public / '_site/pages.json'
        manifest = json.loads(manifest_path.read_text(encoding='utf-8'))
        manifest['origin'] = cls.origin
        manifest_path.write_text(json.dumps(manifest), encoding='utf-8')
        server = subprocess.Popen([php, '-S', f'127.0.0.1:{port}', '-t', str(public)],
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        cls.addClassCleanup(server.wait, timeout=5)
        cls.addClassCleanup(server.terminate)
        for _ in range(50):
            try:
                with urlopen(cls.origin, timeout=0.25):
                    return
            except URLError:
                time.sleep(0.05)
        raise RuntimeError('PHP-сервер не запустился')

    def call(self, operation, *, params=None, payload=None, authenticated=False, origin=None, app_key=None):
        query = urlencode({'op': operation, **(params or {})})
        headers = {}
        raw = None
        if payload is not None:
            headers.update({'Content-Type': 'application/json', 'Origin': origin or self.origin})
            raw = json.dumps(payload).encode('utf-8')
        if authenticated:
            headers['Authorization'] = f'Bearer {self.token}'
        if app_key is not None:
            headers['Authorization'] = f'Bearer {app_key}'
        request = Request(self.origin + '/_site/activity.php?' + query, data=raw, headers=headers)
        with urlopen(request, timeout=5) as response:
            return response.status, json.load(response)

    def test_device_site_key_works_without_legacy_config_and_can_be_revoked(self):
        config = self.state / 'config.json'
        original = config.read_bytes()
        self.addCleanup(config.write_bytes, original)
        config.unlink()
        token = secrets.token_hex(32)
        keys = self.state / 'app-keys'
        keys.mkdir()
        self.addCleanup(shutil.rmtree, keys)
        key_file = keys / (hashlib.sha256(token.encode()).hexdigest() + '.key')
        with self.assertRaises(HTTPError) as unavailable:
            self.call('contact', payload={})
        self.assertEqual(unavailable.exception.code, 503)
        key_file.write_text('smi-site-access/v1\n', encoding='ascii')
        self.assertEqual(self.call('access', app_key=token), (200, {'connected': True, 'analytics': True, 'contact': True}))
        self.assertEqual(self.call('inbox', app_key=token)[0], 200)
        with self.assertRaises(HTTPError) as invalid:
            self.call('contact', payload={})
        self.assertEqual(invalid.exception.code, 400)
        key_file.unlink()
        with self.assertRaises(HTTPError) as revoked:
            self.call('access', app_key=token)
        self.assertEqual(revoked.exception.code, 401)
        config.write_bytes(original)
        self.assertEqual(self.call('access', authenticated=True)[0], 200)

    def test_activity_counts_browser_once_with_idempotent_page_totals(self):
        visitor = secrets.token_hex(16)
        payload = {'visitor': visitor, 'visit': secrets.token_hex(16), 'page': '/',
                   'sections': {'s1': 1250, 's2': 2750}}
        for _ in range(2):
            self.assertEqual(self.call('activity', payload=payload), (200, {'visitors': 1, 'milliseconds': 4000}))
        with self.assertRaises(HTTPError) as reused:
            self.call('activity', payload={**payload, 'page': '/en/'})
        self.assertEqual(reused.exception.code, 400)
        self.assertEqual(self.call('activity', payload={**payload, 'page': '/en/', 'visit': secrets.token_hex(16),
                                                       'sections': {'s1': 2000}}),
                         (200, {'visitors': 1, 'milliseconds': 2000}))
        self.assertEqual(self.call('stats', params={'page': '/'}), (200, {'visitors': 1, 'milliseconds': 4000}))
        with self.assertRaises(HTTPError) as unauthorized:
            self.call('report', params={'page': '/'})
        self.assertEqual(unauthorized.exception.code, 401)
        _, report = self.call('report', params={'page': '/', 'visitor': visitor}, authenticated=True)
        self.assertEqual([row['milliseconds'] for row in report['hours']], [2750, 1250])
        self.assertTrue(all(row['hour'].endswith(':00Z') and len(row['section']) > 2 for row in report['hours']))
        self.assertEqual(report['recent'][0]['visitor'], visitor)
        self.assertTrue((self.state / 'activity.sqlite').is_file())
        with self.assertRaises(HTTPError) as external:
            self.call('activity', payload=payload, origin='https://example.test')
        self.assertEqual(external.exception.code, 400)

    def test_contact_deduplicates_before_telegram_and_requires_key_to_read(self):
        message = {'message': secrets.token_hex(16), 'text': 'Проверка формы на тестовом сервере.'}
        for _ in range(2):
            self.assertEqual(self.call('contact', payload=message), (201, {'id': message['message']}))
        with self.assertRaises(HTTPError) as honeypot:
            self.call('contact', payload={**message, 'fax': 'filled'})
        self.assertEqual(honeypot.exception.code, 400)
        with self.assertRaises(HTTPError) as unauthorized:
            self.call('inbox')
        self.assertEqual(unauthorized.exception.code, 401)
        with self.assertRaises(HTTPError) as retry:
            self.call('retry', authenticated=True)
        self.assertEqual(retry.exception.code, 404)
        _, inbox = self.call('inbox', authenticated=True)
        self.assertEqual(len(inbox['messages']), 1)
        self.assertEqual(inbox['messages'][0]['content'], message['text'])
        self.assertEqual(inbox['messages'][0]['delivery'], 'pending')
        self.assertIsNone(inbox['before'])
