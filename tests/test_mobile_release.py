"""Метка использует настоящий mark_build; чужая подпись и неполная копия не допускаются."""
import json
import os
import shutil
import tempfile
import unittest
import zipfile
from pathlib import Path

from tools.cs.mobile.engine import Studio, copy_source, manifest, fingerprint, write_json
from tools.cs.mobile.release import action
from tools.cs.mobile.termux import prepare, verify

ROOT = Path(__file__).resolve().parents[1]


def marked_release(studio, parent):
    original = studio.call('build', {'mode': 'production'})
    work = parent / 'termux'
    shutil.copytree(studio.release(original['id']), work)
    key = os.urandom(32)
    key_path = parent / 'runtime-mark-key'
    key_path.write_text(key.hex())
    package = prepare(work, key_path)
    return action(studio, 'import_marked', {'archive': str(package)}, {'mark_key': key.hex()}), key, package


class MobileReleaseTest(unittest.TestCase):
    def setUp(self):
        self.temp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.temp)
        self.studio = Studio(self.temp / 'studio', ROOT)
        self.studio.workspace.mkdir()
        copy_source(ROOT, self.studio.workspace)

    def test_real_mark_signed_import_plan_and_host_proof(self):
        from tools.cs.mobile.engine import bound
        with bound(self.studio.workspace, ROOT):
            marked, key, archive = marked_release(self.studio, self.temp)
            self.assertTrue(marked['marked'])
            self.assertTrue(verify(marked['receipt'], key))
            self.assertTrue(any(f.get('method') for f in marked['receipt']['records']))
            self.assertNotEqual(marked['files'], marked['receipt']['original_files'])
            with self.assertRaises(ValueError):
                action(self.studio, 'import_marked', {'archive': str(archive)}, {'mark_key': os.urandom(32).hex()})
            with self.assertRaises(ValueError):
                action(self.studio, 'publish_candidate', {'id': marked['id'], 'approval': 'different'}, {'mark_key': key.hex()})
            # Приложение получает подтверждение Git из своей приватной базы, не из архива.
            from tools.cs.mobile.github import blob_sha
            write_json(self.studio.root / 'private/github-base.json', {'files': {p.relative_to(self.studio.workspace).as_posix(): blob_sha(p.read_bytes()) for p in self.studio.workspace.rglob('*') if p.is_file()}})
            plan = action(self.studio, 'publish_candidate', {'id': marked['id']}, {'mark_key': key.hex()})
            self.assertEqual(plan['files'], marked['files'])
            with self.assertRaises(ValueError):
                self.studio.call('confirm_release', {'id': marked['id'], 'proof': {'files': {}}})
            self.assertIsNone(self.studio.status()['last_release'])
            confirmed = self.studio.call('confirm_release', {'id': marked['id'], 'proof': {'files': marked['files']}})
            self.assertEqual(self.studio.status()['last_release'], marked['id'])
            self.assertTrue(list((self.studio.workspace / 'data/provenance/site-releases').glob('mobile-*/manifest.json')))
            with zipfile.ZipFile(self.studio.call('export')['file']) as archive:
                self.assertNotIn('runtime-mark-key', archive.namelist())

            download = self.studio.root / 'private/download-hosting'
            shutil.copytree(self.studio.release(marked['id']) / 'site', download)
            result = self.studio.call('adopt_download', {'folder': str(download), 'proof': manifest(download)})
            self.assertEqual(result, confirmed)
            self.assertEqual(self.studio.status()['last_published_at'], confirmed['published_at'])

            (download / 'index.html').write_text('<html>Другой выпуск</html>')
            result = self.studio.call('adopt_download', {'folder': str(download), 'proof': manifest(download)})
            self.assertNotEqual(result['id'], confirmed['id'])
            self.assertIsNone(self.studio.status()['last_published_at'])

    def test_signature_covers_source_and_all_bytes(self):
        from tools.cs.mobile.termux import sign
        key = os.urandom(32)
        receipt = {'schema': 'mobile-marked/v1', 'source': 'a', 'files': {'index.html': 'b'}}
        receipt['signature'] = sign(receipt, key)
        self.assertTrue(verify(receipt, key))
        receipt['files']['index.html'] = 'changed'
        self.assertFalse(verify(receipt, key))
