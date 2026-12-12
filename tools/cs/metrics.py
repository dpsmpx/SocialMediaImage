"""Метрики и эксперименты (Д14, Д15; docs/content/EXPERIMENTS_AND_ANALYTICS.md).

Импорт — выгрузка CSV из аналитики площадки, без скрейпинга и без токенов.
Колонка, которой нет в таблице соответствий, не угадывается: она
сохраняется в `unmapped` и перечисляется в выводе.
"""
from __future__ import annotations

import csv
import hashlib
import io
import math
import os
import re
import tempfile
from pathlib import Path

from .common import ROOT, Report, as_date, dump_yaml, load_items, load_yaml, rel, today
from .core.analytics import from_metrics, totals
from .core.content import load_items as load_content
from .core.ledger import Ledger, Publication
from .core.repo import Repo

# Заголовок колонки (без регистра) → поле values. Названия — из выгрузок YouTube Studio (EN/RU)
# и статистики Telegram/VK; дополняется по мере появления настоящих выгрузок.
COLUMNS = {
    "impressions": "impressions", "показы": "impressions",
    "impressions click-through rate (%)": "ctr", "ctr": "ctr",
    "ctr для значков видео (%)": "ctr", "ctr для значков (%)": "ctr",
    "views": "views", "просмотры": "views",
    "watch time (hours)": "watch_time_hours", "время просмотра (часы)": "watch_time_hours",
    "average view duration": "avg_view_duration_s", "средняя продолжительность просмотра": "avg_view_duration_s",
    "retention_30s": "retention_30s",
    "subscribers": "subscribers_gained", "подписчики": "subscribers_gained",
    "likes": "reactions", "отметки «нравится»": "reactions", "реакции": "reactions", "reactions": "reactions",
    "comments added": "comments", "comments": "comments", "комментарии": "comments",
    "shares": "shares", "поделились": "shares", "репосты": "shares", "пересылки": "shares",
    "clicks": "clicks", "клики": "clicks", "переходы": "clicks",
}
TOTAL_ROW = re.compile(r"(?i)^(total|итого|всего)$")
PLATFORMS = {"website", "github", "telegram", "youtube", "vk", "discord", "tiktok"}


def parse_value(raw: str) -> float | None:
    s = raw.strip().replace(" ", " ").rstrip("%").strip()
    if not s:
        return None
    if re.fullmatch(r"\d+:\d{2}(:\d{2})?", s):  # длительность 0:01:23 → секунды
        parts = [int(x) for x in s.split(":")]
        sec = 0
        for p in parts:
            sec = sec * 60 + p
        return float(sec)
    s = s.replace(" ", "")
    if re.fullmatch(r"-?\d{1,3}(,\d{3})+(\.\d+)?", s):  # 1,234 — разряды (как в claims.numbers)
        s = s.replace(",", "")
    else:  # 12,5 — десятичная запятая
        s = s.replace(",", ".")
    try:
        value = float(s)
    except ValueError:
        return None
    return value if math.isfinite(value) else None


def normalize(text: str) -> tuple[dict, dict]:
    """(values, unmapped) из CSV: строка «Итого», иначе единственная строка данных."""
    rows = list(csv.reader(io.StringIO(text)))
    rows = [r for r in rows if any(c.strip() for c in r)]
    if len(rows) < 2:
        raise ValueError("в выгрузке нет строк данных")
    head, data = rows[0], rows[1:]
    total = [r for r in data if r and TOTAL_ROW.match(r[0].strip())]
    if total:
        row = total[0]
    elif len(data) == 1:
        row = data[0]
    else:
        raise ValueError(f"строк данных {len(data)} и нет строки «Итого» — выгрузите один объект или итог")
    values, unmapped = {}, {}
    for h, raw in zip(head, row):
        key = COLUMNS.get(h.strip().lower())
        val = parse_value(raw)
        if key and val is not None:
            values[key] = val
        elif h.strip() and raw.strip() and not TOTAL_ROW.match(raw.strip()):
            unmapped[h.strip()] = raw.strip()
    return values, unmapped


def _period(period_from: str, period_to: str) -> dict:
    try:
        start, end = as_date(period_from), as_date(period_to)
        if start is None or end is None or (start.isoformat(), end.isoformat()) != (period_from, period_to):
            raise ValueError()
    except ValueError:
        raise ValueError("Укажите даты периода в формате ГГГГ-ММ-ДД") from None
    if start > end:
        raise ValueError("Начало периода позже окончания")
    return {"from": period_from, "to": period_to}


def _publication_fields(repo: Repo, publications: dict[str, Publication], publication_id: str,
                        campaign: str | None) -> dict:
    publication = publications.get(publication_id)
    if not publication or publication.last("PUBLISHED") is None:
        raise ValueError(f"{publication_id}: нет завершённой публикации в рабочем журнале")
    identity = {field: publication.first.get(field) for field in ("item", "platform", "variant")}
    if not all(isinstance(value, str) and value for value in identity.values()):
        raise ValueError(f"{publication_id}: неполная запись объекта, площадки или варианта в рабочем журнале")
    recorded_campaign = publication.get("campaign")
    if campaign and recorded_campaign and campaign != recorded_campaign:
        raise ValueError(f"{publication_id}: в журнале записана кампания {recorded_campaign}")
    campaign = recorded_campaign or campaign
    if campaign:
        definition = repo.campaigns().get(campaign)
        if definition is None:
            raise ValueError(f"Кампания {campaign} не найдена")
        if not recorded_campaign and identity["item"] not in (definition.get("items") or []):
            raise ValueError(f"Объект {identity['item']} не входит в кампанию {campaign}")
    return {**identity, "campaign": campaign, "publication_url": publication.remote.get("remote_url")}


def _write_snapshot(doc: dict, out: Path) -> None:
    out.parent.mkdir(parents=True, exist_ok=True)
    fd, name = tempfile.mkstemp(dir=out.parent)
    os.close(fd)
    temporary = Path(name)
    try:
        dump_yaml(doc, temporary)
        temporary.replace(out)
    finally:
        temporary.unlink(missing_ok=True)


def import_csv(item_id: str | None, platform: str | None, file: Path, period_from: str, period_to: str,
               variant: str | None = None, url: str | None = None, *, publication_id: str | None = None,
               campaign: str | None = None, repo: Repo | None = None) -> Path:
    repo = repo or Repo()
    period = _period(period_from, period_to)
    fields = {"item": item_id, "platform": platform, "variant": variant, "publication_url": url}
    if publication_id:
        if not re.fullmatch(r"PUB-[a-f0-9]{12}", publication_id):
            raise ValueError("Укажите идентификатор публикации в формате PUB-…")
        publications = Ledger(repo, "production").publications()
        binding = _publication_fields(repo, publications, publication_id, campaign)
        filename = f"{publication_id}-{period_from}-{period_to}.yaml"
        for field, value in fields.items():
            if value is not None and binding[field] is not None and value != binding[field]:
                raise ValueError(f"{publication_id}: поле {field} расходится с журналом")
        fields.update({key: value for key, value in binding.items() if value is not None})
        fields["publication_id"] = publication_id
    else:
        if campaign:
            raise ValueError("Для привязки к кампании укажите --publication-id")
        if not item_id or not platform:
            raise ValueError("Укажите --publication-id или оба параметра --item и --platform")
        filename = f"{platform}-{today().isoformat()}.yaml"

    item_id = fields["item"]
    if not re.fullmatch(r"CI-[0-9]{4}", item_id) or not any(item.id == item_id for item in load_content(repo)):
        raise ValueError(f"Объект {item_id} не найден")
    if fields["platform"] not in PLATFORMS:
        raise ValueError(f"Площадка {fields['platform']} не поддерживается для импорта метрик")
    out = repo.path("data", "metrics", item_id, filename).absolute()
    if publication_id and not fields.get("campaign") and out.is_file():
        previous_campaign = load_yaml(out).get("campaign")
        if previous_campaign:
            fields["campaign"] = _publication_fields(repo, publications, publication_id, previous_campaign)["campaign"]
    raw = file.read_bytes()
    values, unmapped = normalize(raw.decode("utf-8-sig"))
    doc = {
        "schema": "metrics/v1",
        **fields,
        "period": period,
        "source_file": file.name,  # только имя: локальный путь — личное
        "source_file_sha256": hashlib.sha256(raw).hexdigest(),
        "values": values,
    }
    if unmapped:
        doc["unmapped"] = unmapped
    _write_snapshot(doc, out)
    print(f"записано {rel(out)}: {', '.join(f'{k}={v:g}' for k, v in values.items()) or 'нет значений'}")
    if unmapped:
        print(f"  без соответствия (в unmapped): {', '.join(unmapped)}")
    return out


def campaign_summary(repo: Repo, campaign: str, period_from: str, period_to: str) -> dict:
    period = _period(period_from, period_to)
    if campaign not in repo.campaigns():
        raise ValueError(f"Кампания {campaign} не найдена")
    publications = Ledger(repo, "production").publications()
    seen = set()
    events = []
    for path in sorted(repo.path("data", "metrics").glob("*/*.yaml")):
        doc = load_yaml(path.absolute())
        recorded_period = {key: str(value) for key, value in (doc.get("period") or {}).items()}
        publication_id = doc.get("publication_id")
        if doc.get("campaign") != campaign or recorded_period != period or not publication_id:
            continue
        _check_binding(repo, publications, doc)
        if publication_id in seen:
            raise ValueError(f"{publication_id}: найдено несколько выгрузок за один период")
        seen.add(publication_id)
        events.extend(from_metrics(doc))
    return {
        "campaign": campaign, "period": period, "publications": len(seen),
        "totals": totals([event for event in events if event.kind != "Retention"]),
        "events": [event.as_dict() for event in events],
    }


def _check_binding(repo: Repo, publications: dict[str, Publication], doc: dict) -> None:
    publication_id = doc["publication_id"]
    binding = _publication_fields(repo, publications, publication_id, doc.get("campaign"))
    for field in ("item", "platform", "variant", "campaign", "publication_url"):
        if binding[field] is not None and doc.get(field) != binding[field]:
            raise ValueError(f"{publication_id}: поле {field} расходится с журналом")


def check() -> Report:
    r = Report("metrics — метрики и эксперименты")
    items = {i.id: i for i in load_items()}
    repo = Repo()
    publications = Ledger(repo, "production").publications()
    n_m = n_e = 0
    for p in sorted((ROOT / "data" / "metrics").glob("*/*.yaml")):
        n_m += 1
        d = load_yaml(p)
        it = items.get(d.get("item"))
        if not it:
            r.error(f"{rel(p)}: объекта {d.get('item')} нет")
            continue
        if d.get("publication_id"):
            try:
                _check_binding(repo, publications, d)
            except ValueError as exc:
                r.error(f"{rel(p)}: {exc}")
        elif d.get("variant") and not it.variant(d["variant"]):
            r.error(f"{rel(p)}: варианта {d['variant']} нет в {it.id}")
        per = d.get("period") or {}
        if as_date(per.get("from")) and as_date(per.get("to")) and as_date(per["from"]) > as_date(per["to"]):
            r.error(f"{rel(p)}: период from > to")
        if rel(p) not in it.data.get("metrics", []):
            r.warn(f"{rel(p)}: не указан в metrics объекта {it.id}")
    for p in sorted((ROOT / "data" / "experiments").glob("*.yaml")):
        n_e += 1
        d = load_yaml(p)
        it = items.get(d.get("item"))
        if not it:
            r.error(f"{rel(p)}: объекта {d.get('item')} нет")
            continue
        for v in d.get("variants", []):
            if not it.variant(v):
                r.error(f"{rel(p)}: варианта {v} нет в {it.id}")
        if d.get("status") == "finished" and (d.get("result") is None or d.get("decision") is None):
            r.error(f"{rel(p)}: завершён без result и decision")
        if d.get("status") in ("running", "finished") and not d.get("started"):
            r.error(f"{rel(p)}: запущен без даты started (гипотеза и метрика фиксируются до запуска)")
        if d["id"] not in it.data.get("experiments", []):
            r.warn(f"{rel(p)}: не указан в experiments объекта {it.id}")
    r.note(f"метрик {n_m}, экспериментов {n_e}")
    return r
