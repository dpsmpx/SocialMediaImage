"""Android использует этот же конвейер: пакеты, факты и неизменяемый выпуск (Д56)."""
import json
import shutil
import stat
import tempfile
import unittest
import zipfile
from pathlib import Path

from tools.cs.mobile.engine import Studio, extract, manifest, copy_source, SOURCE_DIRS

ROOT = Path(__file__).resolve().parents[1]


class MobileEngineTest(unittest.TestCase):
    def setUp(self):
        self.temp = Path(tempfile.mkdtemp(prefix="smi-mobile-test-"))
        self.addCleanup(shutil.rmtree, self.temp)
        self.studio = Studio(self.temp / "studio", ROOT)
        self.studio.workspace.mkdir()
        copy_source(ROOT, self.studio.workspace)

    def test_real_site_materials_and_fact_validation_use_existing_core(self):
        materials = self.studio.call("materials")
        self.assertTrue(any(x["id"] == "CI-0003" for x in materials))
        self.assertGreater(len(self.studio.call("facts")), 20)
        checked = self.studio.call("check", {"item": "CI-0003"})
        self.assertEqual(checked["errors"], 0, checked)
        variant = next((self.studio.workspace / "content/items").glob("CI-0003*/variants/website.ru.md"))
        variant.write_text(variant.read_text() + "\nНовая подтверждённая величина: 999999993 строк.\n")
        checked = self.studio.call("check", {"item": "CI-0003"})
        self.assertGreater(checked["errors"], 0)

    def test_full_site_snapshot_export_and_later_edit_are_independent(self):
        release = self.studio.call("build")
        folder = self.studio.release(release["id"])
        self.assertTrue((folder / "site/index.html").is_file())
        self.assertGreater(release["pages"], 10)
        self.assertEqual(manifest(folder / "site"), release["files"])
        exported = self.studio.call("export", {"id": release["id"]})
        with zipfile.ZipFile(exported["file"]) as z:
            self.assertIn("site/index.html", z.namelist())
            self.assertIn("source/data/facts/facts.yaml", z.namelist())
            self.assertNotIn("source/.git/config", z.namelist())
        cfg = self.studio.workspace / "data/website/site.yaml"
        cfg.write_text(cfg.read_text() + "\n# внешняя правка\n")
        self.assertEqual(manifest(folder / "site"), release["files"])
        self.assertIsNone(self.studio.status()["last_release"])
        with self.assertRaises(ValueError):
            self.studio.call("confirm_release", {"id": release["id"], "proof": {"files": release["files"]}})

    def test_failed_or_incomplete_host_proof_does_not_replace_last_release(self):
        release = self.studio.call("build", {"mode": "production"})
        self.assertEqual(release["errors"], [])
        self.assertEqual(release["validation"]["errors"], 0)
        with self.assertRaises(ValueError):
            self.studio.call("confirm_release", {"id": release["id"], "proof": {"files": {}}})
        self.assertIsNone(self.studio.status()["last_release"])
        # Даже правильная карта хостинга не делает непомеченную сборку разрешённой.
        with self.assertRaisesRegex(ValueError, "метка"):
            self.studio.call("confirm_release", {"id": release["id"], "proof": {"files": release["files"]}})
        self.assertIsNone(self.studio.status()["last_release"])

    def test_malformed_import_keeps_whole_existing_project(self):
        before = manifest(self.studio.workspace)
        archive = self.temp / "bad.zip"
        with zipfile.ZipFile(archive, "w") as z:
            z.writestr("source/data/website/site.yaml", "schema: site/v999\n")
        with self.assertRaises(ValueError):
            self.studio.call("import", {"archive": str(archive)})
        self.assertEqual(before, manifest(self.studio.workspace))

    def test_opaque_named_access_file_is_not_exported(self):
        secret = "gh" + "p_" + "x" * 36
        (self.studio.workspace / "docs/ordinary.txt").write_text(secret)
        with self.assertRaisesRegex(ValueError, "обнаружены доступы"):
            self.studio.call("build")
        self.assertEqual(list(self.studio.releases.iterdir()), [])
        (self.studio.workspace / "docs/ordinary.txt").write_text(json.dumps({"schema": "smi-access/v1", "mark_key": "abcd" * 16}))
        with self.assertRaisesRegex(ValueError, "Профиль подключений"):
            self.studio.call("build")
        self.assertEqual(list(self.studio.releases.iterdir()), [])

    def test_downloaded_copy_has_unknown_publication_date_and_is_offline(self):
        downloaded = self.studio.root / "private/download-test"
        downloaded.mkdir()
        (downloaded / "index.html").write_text("<html>Ранее опубликованный сайт</html>")
        (downloaded / "a.css").write_text("body{}")
        release = self.studio.call("adopt_download", {"folder": str(downloaded), "proof": manifest(downloaded)})
        self.assertEqual(self.studio.status()["last_release"], release["id"])
        self.assertIsNone(self.studio.status()["last_published_at"])
        self.assertFalse(release["source_matched"])
        duplicate = self.studio.call("adopt_download", {"folder": str(downloaded), "proof": manifest(downloaded)})
        self.assertEqual(duplicate["id"], release["id"])
        self.assertEqual(len(self.studio.status()["releases"]), 1)
        shutil.rmtree(downloaded)
        self.assertTrue((self.studio.release(release["id"]) / "site/a.css").is_file())
        self.assertTrue(Path(self.studio.call("export")["file"]).exists())

    def test_archive_paths_links_duplicates_and_private_files_are_refused(self):
        cases = ["../escape", "/escape", "source/../../escape", "source\\escape", "C:/escape",
                 "source//escape", "source/.git/config", "source/key.pem", "source/.env"]
        for index, name in enumerate(cases):
            with self.subTest(name=name):
                archive = self.temp / f"bad-{index}.zip"
                with zipfile.ZipFile(archive, "w") as z:
                    z.writestr(name, "x")
                with self.assertRaises(ValueError):
                    extract(archive, self.temp / f"out-{index}")
        archive = self.temp / "link.zip"
        with zipfile.ZipFile(archive, "w") as z:
            info = zipfile.ZipInfo("source/link")
            info.create_system = 3
            info.external_attr = (stat.S_IFLNK | 0o777) << 16
            z.writestr(info, "../../elsewhere")
        with self.assertRaises(ValueError):
            extract(archive, self.temp / "out-link")
        self.assertFalse((self.temp / "escape").exists())
