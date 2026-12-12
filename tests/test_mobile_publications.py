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

    def test_website_review_opens_the_page_from_the_requested_snapshot(self):
        for item, variant, path in (
            ('CI-0001', 'website.ru', '/about/'),
            ('CI-0002', 'website.en', '/en/progress/'),
        ):
            detail = self.studio.call('post_detail', {'item': item, 'variant': variant})
            review = self.studio.call('review_variant', detail)
            self.assertEqual(review['review_path'], path)
            html = self.studio.release(review['id']) / 'site' / path.strip('/') / 'index.html'
            content = html.read_text()
            self.assertIn(f"<h1>{detail['title']}</h1>", content)
            if item == 'CI-0001':
                self.assertIn(detail['media'][0]['name'], content)
            else:
                self.assertIn('<figure', content)
            self.assertEqual(self.studio.call('post_detail', detail)['approval'], detail['approval'])

        before = set(self.studio.releases.iterdir())
        with self.assertRaisesRegex(ValueError, 'изменился после просмотра'):
            self.studio.call('review_variant', {**detail, 'sha': 'stale-view'})
        self.assertEqual(set(self.studio.releases.iterdir()), before)
        self.assertIsNone(self.studio.status()['last_release'])

    def test_manual_record_rejects_other_host(self):
        detail = self.studio.call('post_detail', {'item': 'CI-0001', 'variant': 'github.en'})
        data = {k: detail[k] for k in ('item', 'variant', 'sha', 'destination')}
        before = self.studio.call('publications')
        with self.assertRaises(ValueError):
            self.studio.call('record_manual', {**data, 'url': 'https://example.com/post'})
        self.assertEqual(before, self.studio.call('publications'))

    def test_changed_sealed_canonical_is_reported_and_cannot_be_resealed(self):
        from tools.cs.mobile.engine import manifest
        canonical = next((self.studio.workspace / 'content/items').glob('CI-0003*/canonical/v1.md'))
        canonical.write_text(canonical.read_text() + '\nВнешняя правка зафиксированной версии.\n')
        checked = self.studio.call('check', {'item': 'CI-0003'})
        self.assertGreater(checked['errors'], 0)
        self.assertTrue(any('после фиксации' in f['message'] for f in checked['findings']))
        detail = self.studio.call('post_detail', {'item': 'CI-0003', 'variant': 'website.ru'})
        data = {k: detail[k] for k in ('item', 'variant', 'sha', 'destination')}
        before = manifest(self.studio.workspace)
        with self.assertRaisesRegex(ValueError, 'после фиксации'):
            self.studio.call('prepare_variant', data)
        self.assertEqual(before, manifest(self.studio.workspace))

    def test_imported_new_canonical_can_be_validated_and_prepared_without_editor(self):
        from tools.cs.core.content import find, save_item
        from tools.cs.core import textdoc
        from tools.cs.common import sha256_file
        item = find(Repo(self.studio.workspace), 'CI-0003')
        original = item.canon()
        old_sha = sha256_file(original.path)
        number = max(cv.version for cv in item.versions()) + 1
        new = textdoc.TextDoc(dict(original.doc.meta), original.doc.body)
        new.meta.update(version=number, trust='unverified', date='2026-11-14', change_note='Новая импортированная версия')
        textdoc.save(new, item.dir / f'canonical/v{number}.md')
        item.data['canonical']['current'] = number
        item.data['canonical']['versions'].append({'version': number, 'file': f'canonical/v{number}.md', 'date': '2026-11-14'})
        save_item(item)
        variant = item.variants()['website.ru']
        variant.doc.meta.update(source_version=number, trust='unverified', status='draft', approval=None, deps={})
        textdoc.save(variant.doc, variant.path)
        detail = self.studio.call('post_detail', {'item': 'CI-0003', 'variant': 'website.ru'})
        data = {k: detail[k] for k in ('item', 'variant', 'sha', 'destination')}
        self.studio.call('prepare_variant', data)
        fresh = find(Repo(self.studio.workspace), 'CI-0003')
        self.assertTrue(fresh.canon(number).sealed)
        self.assertEqual(sha256_file(original.path), old_sha)
        self.assertEqual(self.studio.call('post_detail', data)['approval'], 'none')
        self.studio.call('approve_variant', data)
        self.assertEqual(self.studio.call('post_detail', data)['approval'], 'valid')
