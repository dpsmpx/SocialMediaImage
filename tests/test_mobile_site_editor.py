"""Редактор правит источники dpsmpx.com. Созданные сборки и канон сохраняют свои гейты."""
import base64
import copy
import tempfile
import unittest
from pathlib import Path

from tools.cs.core.content import approval_state, find
from tools.cs.core.repo import Repo
from tools.cs.mobile.engine import Studio, copy_source
from tools.cs.site.build import SiteBuild
from tools.cs.site.presentation import SOURCE

ROOT = Path(__file__).resolve().parents[1]
PNG = base64.b64decode('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a0AAAAABJRU5ErkJggg==')


class SiteEditorTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.studio = Studio(self.root, ROOT)
        self.studio.workspace.mkdir()
        copy_source(ROOT, self.studio.workspace)
        self.current = self.studio.call('editor_open')

    def call(self, operation, **data):
        self.current = self.studio.call(operation, {**data, 'revision': self.current['revision']})
        return self.current

    def html(self, route):
        return (self.root / 'private/editor-previews' / self.current['version'] / (route.lstrip('/') + 'index.html')).read_text()

    def test_presentation_creates_local_pages_with_media_and_production_approval(self):
        token = 'a' * 32
        incoming = self.root / 'private/editor-import' / token
        incoming.parent.mkdir()
        incoming.write_bytes(PNG)
        settings = copy.deepcopy(self.current['presentation'])
        block = 's-1234567890123456'
        settings['pages']['/notes/'] = {'created': True, 'title': 'Заметки', 'menu': True,
                                      'sections': [{'id': block, 'title': 'Проверка', 'text': '<b>Текст</b>', 'alt': 'Иллюстрация'}]}
        settings['navigation']['ru'] = [{'path': '/notes/', 'label': 'Новости редактора'}]
        settings['palette']['dark'] = {'line': '#3A3B40'}
        self.call('editor_save_presentation', value=settings, imageToken=token, path='/notes/', section=block)
        self.assertIn('&lt;b&gt;Текст&lt;/b&gt;', self.html('/notes/'))
        self.assertIn('alt="Иллюстрация"', self.html('/notes/'))
        self.assertIn('Новости редактора', self.html('/'))
        production = self.root / 'production'
        report = SiteBuild(Repo(self.studio.workspace), 'production').build(production)
        self.assertTrue(any('Оформление сайта изменено' in msg for msg in report.errors))
        self.assertFalse((production / 'notes/index.html').exists())
        self.call('editor_approve_presentation')
        report = SiteBuild(Repo(self.studio.workspace), 'production').build(production)
        self.assertIn('/notes/', report.pages)
        self.assertNotIn('data-smi-section', (production / 'notes/index.html').read_text())
        self.assertIn('--line: #3A3B40', (production / 'style.css').read_text())

    def test_invalid_theme_rolls_back_and_external_changes_require_reload(self):
        settings = copy.deepcopy(self.current['presentation'])
        settings['palette']['dark'] = {'paper': '#111214'}
        with self.assertRaisesRegex(ValueError, 'контраст'):
            self.call('editor_save_presentation', value=settings)
        self.assertFalse((self.studio.workspace / SOURCE).exists())
        path = self.studio.workspace / 'data/website/path.yaml'
        with path.open('a') as handle:
            handle.write('\n# Правка из файлового менеджера\n')
        with self.assertRaisesRegex(ValueError, 'Рабочая копия изменилась'):
            self.call('editor_save_presentation', value=settings)

    def test_edit_article_creates_new_canon_and_undo_preserves_previous(self):
        ids = ['CI-0003', 'website.ru']
        initial = self.studio.call('editor_variant', {'ids': ids})
        item = find(Repo(self.studio.workspace), ids[0])
        original = item.canon(3).path.read_bytes()
        blocks = initial['blocks'] + [{'kind': 'para', 'level': 0, 'lines': [[{'kind': 'text', 'text': 'Заметка автора для редактора.', 'url': ''}]]}]
        self.call('editor_save_variant', **{**initial, 'blocks': blocks})
        item = find(Repo(self.studio.workspace), ids[0])
        self.assertEqual(item.canon(3).path.read_bytes(), original)
        self.assertIn('Заметка автора для редактора', item.canon(4).doc.body)
        self.assertEqual(approval_state(item.variants()['website.ru']), 'none')
        self.call('editor_undo')
        item = find(Repo(self.studio.workspace), ids[0])
        self.assertIsNone(item.canon(4))
        self.assertEqual(approval_state(item.variants()['website.ru']), 'valid')

    def test_new_article_has_editable_variant_and_can_be_approved(self):
        self.call('editor_create_article', title='Заметки об инструментах', slug='editor-check', lang='ru',
                  objective='Рассказать читателю об инструментах редактора', audience='developers')
        ids = self.current['pages']['/articles/editor-check/']['entry']
        original = self.studio.call('editor_variant', {'ids': ids})
        blocks = [{'kind': 'para', 'level': 0, 'lines': [[{'kind': 'text', 'text': 'Заметки по работе над текстом.', 'url': ''}]]}]
        self.call('editor_save_variant', **{**original, 'blocks': blocks})
        current = self.studio.call('editor_variant', {'ids': ids})
        self.call('editor_approve_variant', ids=ids, sha=current['sha'])
        item = find(Repo(self.studio.workspace), ids[0])
        self.assertTrue(item.canon(1).sealed)
        self.assertEqual(approval_state(item.variants()['website.ru']), 'valid')
