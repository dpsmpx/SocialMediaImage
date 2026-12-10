"""Проверка документов по JSON Schema с приведением дат YAML к строкам."""
from __future__ import annotations

import datetime as _dt
from urllib.parse import urlsplit

import jsonschema

from .common import ROOT, load_json

_cache: dict[str, dict] = {}


def normalize(value):
    """YAML превращает 2026-10-04 в date; схема ждёт строку ISO."""
    if isinstance(value, (_dt.date, _dt.datetime)):
        return value.isoformat()
    if isinstance(value, dict):
        return {k: normalize(v) for k, v in value.items()}
    if isinstance(value, list):
        return [normalize(v) for v in value]
    return value


def schema(name: str) -> dict:
    if name not in _cache:
        _cache[name] = load_json(ROOT / "schemas" / f"{name}.schema.json")
    return _cache[name]


def errors(doc, name: str) -> list[str]:
    definition = schema(name)
    # Схема загружена из локального файла, но старые $id относительные.
    # Абсолютная retrieval-идентичность предотвращает повторное присоединение
    # content_item/v1 при нескольких локальных $ref в мобильном jsonschema 4.17.
    # Предикаты схемы и фрагментные ссылки не меняются, сетевого разрешения нет.
    def local_refs(value):
        if isinstance(value, dict):
            return all((k != "$ref" or isinstance(v, str) and v.startswith("#")) and local_refs(v) for k, v in value.items())
        if isinstance(value, list):
            return all(local_refs(v) for v in value)
        return True
    if definition.get("$id") and not urlsplit(definition["$id"]).scheme and local_refs(definition):
        definition = {**definition, "$id": f"https://schemas.socialmediaimage.invalid/{name}.schema.json"}
    validator = jsonschema.Draft202012Validator(definition, format_checker=jsonschema.FormatChecker())
    out = []
    for e in sorted(validator.iter_errors(normalize(doc)), key=lambda e: list(e.absolute_path)):
        where = "/".join(str(p) for p in e.absolute_path) or "(корень)"
        out.append(f"{where}: {e.message}")
    return out
