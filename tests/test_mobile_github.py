"""Синхронизация не теряет локальное и не пишет main даже при гонках."""
import copy
import json
import shutil
import tempfile
import unittest
from pathlib import Path

from tools.cs.mobile.engine import Studio, copy_source, manifest
from tools.cs.mobile.github import Sync, GitHub, blob_sha

ROOT = Path(__file__).resolve().parents[1]


class FakeGitHub:
    prefix = staticmethod(GitHub.prefix)
    def __init__(self, workspace):
        self.bodies = {p.relative_to(workspace).as_posix(): p.read_bytes() for p in workspace.rglob('*') if p.is_file()}
        self.head = 'a' * 40
        self.calls = []
    def snapshot(self, slug):
        return {'repository': slug, 'branch': 'main', 'head': self.head, 'tree': 'b' * 40,
                'files': {n: blob_sha(b) for n, b in self.bodies.items()}}
    def blob(self, slug, sha):
        return next(b for b in self.bodies.values() if blob_sha(b) == sha)
    def request(self, method, path, data=None):
        self.calls.append((method, path, data))
        if path.endswith('/git/blobs'):
            import base64
            return {'sha': blob_sha(base64.b64decode(data['content']))}
        if path.endswith('/pulls'):
            return {'number': 2, 'html_url': 'https://github.com/example/studio/pull/2'}
        return {'sha': 'c' * 40}


class SyncTest(unittest.TestCase):
    def setUp(self):
        self.temp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.temp)
        self.studio = Studio(self.temp / 'studio', ROOT)
        self.studio.workspace.mkdir()
        copy_source(ROOT, self.studio.workspace)
        self.api = FakeGitHub(self.studio.workspace)
        self.sync = Sync(self.studio, self.api, 'example/studio')

    def test_first_connection_and_two_sided_conflict_keep_both_copies(self):
        local = self.studio.workspace / 'docs/mobile-note.md'
        local.write_text('Локальная запись')
        self.api.bodies['docs/mobile-note.md'] = b'GitHub copy'
        preview = self.sync.preview()
        self.assertGreaterEqual(preview['conflicts'], 1)
        before = local.read_bytes()
        self.sync.pull(preview['id'])
        self.assertEqual(local.read_bytes(), before)
        other = self.studio.workspace / 'data/sync-conflicts' / preview['id'] / 'docs/mobile-note.md'
        self.assertEqual(other.read_bytes(), b'GitHub copy')
        self.assertTrue(list((self.studio.root / 'backups').glob('github-*/local/docs/mobile-note.md')))

    def test_local_or_remote_change_after_preview_prevents_writes(self):
        preview = self.sync.preview()
        before = manifest(self.studio.workspace)
        self.api.head = 'f' * 40
        with self.assertRaisesRegex(ValueError, 'GitHub изменился'):
            self.sync.pull(preview['id'])
        self.assertEqual(before, manifest(self.studio.workspace))
        preview = self.sync.preview()
        (self.studio.workspace / 'docs/new.md').write_text('new')
        with self.assertRaisesRegex(ValueError, 'Локальные файлы'):
            self.sync.push(preview['id'])
        self.assertEqual(self.api.calls, [])

    def test_push_only_creates_draft_branch_and_pr(self):
        preview = self.sync.preview()
        self.sync.pull(preview['id'])
        (self.studio.workspace / 'docs/mobile-note.md').write_text('Проверяемое дополнение')
        preview = self.sync.preview()
        # check() uses the same bound as the mobile dispatcher.
        from tools.cs.mobile.engine import bound
        with bound(self.studio.workspace, ROOT):
            result = self.sync.push(preview['id'])
        self.assertEqual(result['number'], 2)
        refs = [d for _, p, d in self.api.calls if p.endswith('/git/refs')]
        self.assertTrue(refs[0]['ref'].startswith('refs/heads/mobile/draft-'))
        self.assertFalse(any(method in {'PATCH', 'PUT', 'DELETE'} for method, _, _ in self.api.calls))
        self.assertTrue([d for _, p, d in self.api.calls if p.endswith('/pulls')][0]['draft'])

    def test_transport_error_never_displays_token_or_redirects(self):
        import urllib.error
        from unittest.mock import Mock
        api = GitHub('synthetic-value')
        api._opener.open = Mock(side_effect=urllib.error.HTTPError('url', 401, 'secret response', {}, None))
        with self.assertRaises(ValueError) as error:
            api.request('GET', '/user')
        self.assertNotIn('secret', str(error.exception))
        self.assertNotIn('synthetic-value', str(error.exception))
