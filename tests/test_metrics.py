import io
import json
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch

from tools.cs.__main__ import main
from tools.cs.common import dump_yaml, load_yaml
from tools.cs.core.ledger import Ledger
from tools.cs.core.repo import Repo
from tools.cs.metrics import campaign_summary, import_csv, normalize, parse_value
from tools.cs.validate import schema_errors

CSV = """Content,Video title,Views,Watch time (hours),Average view duration,Impressions,Impressions click-through rate (%),Unknown column
Total,,120,3.5,0:01:45,2000,4.5,x
abc,Video,120,3.5,0:01:45,2000,4.5,y
"""


class MetricsTest(unittest.TestCase):
    def test_total_row(self):
        values, unmapped = normalize(CSV)
        self.assertEqual(values["views"], 120)
        self.assertEqual(values["avg_view_duration_s"], 105)
        self.assertEqual(values["ctr"], 4.5)
        self.assertIn("Unknown column", unmapped)

    def test_parse_values(self):
        self.assertEqual(parse_value("1 234"), 1234)
        self.assertEqual(parse_value("12,5%"), 12.5)
        self.assertEqual(parse_value("1,234"), 1234)
        self.assertIsNone(parse_value(""))
        self.assertIsNone(parse_value("NaN"))

    def test_many_rows_without_total(self):
        with self.assertRaises(ValueError):
            normalize("Views\n1\n2\n")


class PublicationMetricsTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.repo = Repo(Path(temp.name))
        self.item = "CI-0101"
        self.campaign = "CMP-0101"
        self.period = ("2026-12-01", "2026-12-08")
        self.file = self.repo.path("export.csv")
        self.file.write_text("Views,Retention_30s,CTR\n50,65,2.1\n", encoding="utf-8")
        dump_yaml({"id": self.item}, self.repo.path("content", "items", "CI-0101-sample", "item.yaml"))
        dump_yaml({"id": self.campaign, "items": [self.item]}, self.repo.path("data", "campaigns", f"{self.campaign}.yaml"))
        dump_yaml({"id": "CMP-0102", "items": []}, self.repo.path("data", "campaigns", "CMP-0102.yaml"))

    def publication(self, letter, platform="telegram", campaign=None, environment="production", state="PUBLISHED"):
        pid = "PUB-" + letter * 12
        Ledger(self.repo, environment).append({
            "publication_id": pid, "idempotency_key": letter * 64, "event": state,
            "item": self.item, "platform": platform, "variant": f"{platform}.ru",
            "campaign": campaign, "remote_url": f"https://example.test/{letter}",
        })
        return pid

    def import_for(self, pid, *period, **kwargs):
        with redirect_stdout(io.StringIO()):
            return import_csv(None, None, self.file, *(period or self.period), publication_id=pid, repo=self.repo, **kwargs)

    def test_cli_imports_linked_csv_and_summary_counts_only_the_requested_exact_period(self):
        pid = self.publication("a", campaign=self.campaign)
        website = self.publication("b", platform="website", campaign=self.campaign)
        args = ["--campaign", self.campaign, "--from", self.period[0], "--to", self.period[1]]
        with patch("tools.cs.metrics.Repo", return_value=self.repo), redirect_stdout(io.StringIO()):
            self.assertEqual(main(["metrics", "import", "--publication-id", pid, "--file", str(self.file), *args]), 0)
        one = self.import_for(pid)
        self.assertEqual(load_yaml(one)["publication_url"], "https://example.test/a")
        self.assertEqual(load_yaml(one)["variant"], "telegram.ru")
        self.assertEqual(schema_errors(load_yaml(one), "metrics"), [])
        self.file.write_text("Views,Retention_30s,CTR\n70,75,3\n", encoding="utf-8")
        self.assertEqual(self.import_for(pid), one)
        self.import_for(website)
        self.assertNotEqual(self.import_for(pid, "2026-12-01", "2026-12-31"), one)
        with patch("tools.cs.__main__.Repo", return_value=self.repo), redirect_stdout(io.StringIO()) as stdout:
            self.assertEqual(main(["metrics", "summary", *args, "--json"]), 0)
        report = json.loads(stdout.getvalue())
        self.assertEqual(report["publications"], 2)
        self.assertEqual(report["totals"], {"telegram": {"View": 70}, "website": {"View": 70}})
        self.assertEqual({event["publication_id"] for event in report["events"]}, {pid, website})
        self.assertEqual({event["campaign"] for event in report["events"]}, {self.campaign})
        self.assertIn("Retention", {event["kind"] for event in report["events"]})
        before = one.read_bytes()
        self.file.write_text("Views\n10\n20\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "нет строки «Итого»"):
            self.import_for(pid)
        self.assertEqual(one.read_bytes(), before)

    def test_wrong_identity_or_unpublished_export_cannot_be_attributed(self):
        pid = self.publication("a", campaign=self.campaign)
        staging = self.publication("b", environment="staging")
        scheduled = self.publication("c", state="SCHEDULED")
        with self.assertRaisesRegex(ValueError, "platform"):
            import_csv(None, "youtube", self.file, *self.period, publication_id=pid, repo=self.repo)
        with self.assertRaisesRegex(ValueError, "записана кампания"):
            self.import_for(pid, campaign="CMP-0102")
        for invalid in (staging, scheduled):
            with self.assertRaisesRegex(ValueError, "нет завершённой публикации"):
                self.import_for(invalid)
        self.assertEqual(list(self.repo.path("data", "metrics").glob("*/*.yaml")), [])

    def test_campaign_can_be_assigned_to_an_existing_member_and_duplicates_are_rejected(self):
        pid = self.publication("a")
        with self.assertRaisesRegex(ValueError, "не входит в кампанию"):
            self.import_for(pid, campaign="CMP-0102")
        path = self.import_for(pid, campaign=self.campaign)
        self.assertEqual(self.import_for(pid), path)
        self.assertEqual(campaign_summary(self.repo, self.campaign, *self.period)["publications"], 1)
        dump_yaml(load_yaml(path), path.with_name("duplicate.yaml"))
        with self.assertRaisesRegex(ValueError, "несколько выгрузок"):
            campaign_summary(self.repo, self.campaign, *self.period)

    def test_legacy_import_keeps_its_filename_and_validates_the_period(self):
        with patch.dict("os.environ", {"CS_TODAY": "2026-12-12"}), redirect_stdout(io.StringIO()):
            path = import_csv(self.item, "telegram", self.file, *self.period, repo=self.repo)
        self.assertEqual(path.name, "telegram-2026-12-12.yaml")
        self.assertNotIn("publication_id", load_yaml(path))
        with self.assertRaisesRegex(ValueError, "Начало периода"):
            import_csv(self.item, "telegram", self.file, *reversed(self.period), repo=self.repo)


if __name__ == "__main__":
    unittest.main()
