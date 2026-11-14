"""Одобрение/пакеты Android не меняют статусы публикаций без результата."""
import json
import shutil
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from tools.cs.mobile.engine import Studio, copy_source
from tools.cs.mobile.github import blob_sha
from tools.cs.mobile.publications import committed
from tools.cs.core.repo import Repo

ROOT = Path(__file__).resolve().parents[1]


class MobilePublicationsTest(unittest.TestCase):
    def setUp(self):
        self.temp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.temp)
        self.studio = Studio(self.temp / 'studio', ROOT)
        self.studio.workspace.mkdir()
        copy_source(ROOT, self.studio.workspace)

    def test_approval_matches_viewed_bytes_and_export_is_not_publication(self):
        detail = self.studio.call('post_detail', {'item': 'CI-0001', 'variant': 'telegram.ru'})
        data = {k: detail[k] for k in ('item', 'variant', 'sha', 'destination', 'destination_sha')}
        with self.assertRaises(ValueError):
            self.studio.call('approve_variant', {**data, 'sha': 'stale-view'})
        self.studio.call('prepare_variant', data)
        self.studio.call('approve_variant', data)
        checked = self.studio.call('post_detail', data)
        self.assertEqual(checked['approval'], 'valid')
        before = self.studio.call('publications')
        exported = self.studio.call('export_post', data)
        self.assertTrue(Path(exported['file']).is_file())
        self.assertEqual(before, self.studio.call('publications'))
        variant = next((self.studio.workspace / 'content/items').glob('CI-0001*/variants/telegram.ru.md'))
        variant.write_text(variant.read_text() + '\nВнешняя правка.\n')
        with self.assertRaisesRegex(ValueError, 'изменился после просмотра'):
            self.studio.call('export_post', data)

    def test_canonical_commit_proof_comes_from_private_git_snapshot(self):
        repo = Repo(self.studio.workspace)
        file = next((repo.root / 'content/items').glob('CI-0003*/canonical/v*.md'))
        self.assertFalse(committed(self.studio, repo, file))
        state = self.studio.root / 'private/github-base.json'
        state.write_text(json.dumps({'files': {file.relative_to(repo.root).as_posix(): blob_sha(file.read_bytes())}}))
        self.assertTrue(committed(self.studio, repo, file))
        file.write_text(file.read_text() + 'changed')
        self.assertFalse(committed(self.studio, repo, file))

    def test_manual_record_rejects_other_host(self):
        detail = self.studio.call('post_detail', {'item': 'CI-0001', 'variant': 'github.en'})
        data = {k: detail[k] for k in ('item', 'variant', 'sha', 'destination')}
        before = self.studio.call('publications')
        with self.assertRaises(ValueError):
            self.studio.call('record_manual', {**data, 'url': 'https://example.com/post'})
        self.assertEqual(before, self.studio.call('publications'))
