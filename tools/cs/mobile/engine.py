"""Локальные проекты, проверяемые сборки и обмен пакетами Android (Д56).

Этот код также исполняется тестами на обычном Python. Сеть, доступы и
подтверждение действий принадлежат Android-службе, не импортируемому пакету.
"""
from __future__ import annotations

import contextlib
import datetime as dt
import hashlib
import json
import os
import re
import shutil
import stat
import threading
import uuid
import zipfile
from pathlib import Path, PurePosixPath

import yaml

SOURCE_DIRS = ("data", "content", "website", "assets", "schemas", "templates", "prompts", "docs", "dpprofile")
MAX_FILES = 20000
MAX_FILE = 64 * 1024 * 1024
MAX_TOTAL = 768 * 1024 * 1024
ID = re.compile(r"[0-9a-f]{32}")
LOCK = threading.RLock()
PRIVATE_NAMES = {".git", ".ssh", ".aws", ".secrets", ".env", "local.properties", "credentials.json"}
PRIVATE_SUFFIXES = {".pem", ".key", ".keystore", ".jks", ".p12", ".pfx"}


def check_secret_bytes(raw: bytes, name: str = "") -> None:
    """Тот же детектор, что у CLI; значение секрета и имя файла в ошибку не выводятся."""
    from ..secrets import scan_text
    text = raw.decode("utf-8", errors="ignore")
    # 32 байта ключа метки сами по себе не отличимы от обычного хэша.
    # Явный профиль подключений исключается целиком, при любом имени файла.
    if text.lstrip("\ufeff \r\n\t").startswith("{"):
        try:
            profile = json.loads(text.lstrip("\ufeff"))
        except (ValueError, RecursionError):
            profile = None
        if isinstance(profile, dict) and profile.get("schema") == "smi-access/v1":
            raise ValueError("Профиль подключений не включается в рабочие материалы и обмен")
    if any(level == "error" for level, _, _ in scan_text(text)):
        raise ValueError("В материалах обнаружены доступы. Уберите их из рабочего проекта перед обменом")


def now() -> str:
    return dt.datetime.now(dt.timezone.utc).isoformat()


def digest(path: Path) -> str:
    value = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(65536), b""):
            value.update(chunk)
    return value.hexdigest()


def write_json(path: Path, data) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temp = path.with_name(path.name + ".tmp-" + uuid.uuid4().hex)
    try:
        with temp.open("w", encoding="utf-8") as stream:
            json.dump(data, stream, ensure_ascii=False, indent=2, default=str)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temp, path)
    finally:
        temp.unlink(missing_ok=True)


def public_path(name: str) -> bool:
    p = PurePosixPath(name)
    return bool(name) and "\\" not in name and not p.is_absolute() and all(
        part not in {"", ".", ".."} and part not in PRIVATE_NAMES and not part.startswith(".env.")
        and ":" not in part and not any(ord(c) < 32 for c in part) for part in p.parts
    ) and p.suffix.lower() not in PRIVATE_SUFFIXES


def files(root: Path):
    if not root.is_dir():
        return
    count = total = 0
    for p in sorted(root.rglob("*")):
        rel = p.relative_to(root).as_posix()
        if p.is_symlink():
            raise ValueError("Символические ссылки в пакете запрещены: " + rel)
        if not p.is_file() or not public_path(rel):
            continue
        count += 1
        size = p.stat().st_size
        total += size
        if size > MAX_FILE or total > MAX_TOTAL or count > MAX_FILES:
            raise ValueError("Превышен размер проекта или файла")
        yield p


def manifest(root: Path) -> dict[str, str]:
    return {p.relative_to(root).as_posix(): digest(p) for p in files(root)}


def fingerprint(values: dict) -> str:
    return hashlib.sha256(json.dumps(values, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def copy_source(source: Path, target: Path) -> None:
    before = {}
    total = 0
    for directory in SOURCE_DIRS:
        for p in files(source / directory):
            rel = p.relative_to(source)
            total += p.stat().st_size
            if total > MAX_TOTAL or len(before) >= MAX_FILES:
                raise ValueError("Превышен общий размер исходного проекта")
            dest = target / rel
            dest.parent.mkdir(parents=True, exist_ok=True)
            value = digest(p)
            check_secret_bytes(p.read_bytes())
            shutil.copyfile(p, dest)
            if digest(dest) != value or digest(p) != value:
                raise ValueError("Файл изменён во время копирования: " + str(rel))
            before[rel.as_posix()] = value
    if not before:
        raise ValueError("В проекте нет рабочих материалов")
    after = {p.relative_to(source).as_posix(): digest(p) for directory in SOURCE_DIRS for p in files(source / directory)}
    if before != after:
        raise ValueError("Проект изменился во время копирования; повторите операцию")


def extract(archive: Path, out: Path) -> None:
    """Ограничения действуют и на заявленные размеры, и на реально распакованные байты."""
    seen = set()
    total = 0
    out.mkdir(parents=True, exist_ok=False)
    with zipfile.ZipFile(archive) as z:
        entries = z.infolist()
        if len(entries) > MAX_FILES:
            raise ValueError("В ZIP слишком много файлов")
        for entry in entries:
            name = entry.filename.rstrip("/")
            # PurePath нормализует a/../b и a//b: проверяем исходные компоненты до него.
            if not public_path(name) or any(x in {"", ".", ".."} for x in name.split("/")):
                raise ValueError("Недопустимый путь ZIP: " + name[:120])
            key = name.casefold()
            if key in seen:
                raise ValueError("Повтор пути в ZIP")
            seen.add(key)
            mode = entry.external_attr >> 16
            if stat.S_ISLNK(mode) or (stat.S_IFMT(mode) not in (0, stat.S_IFREG, stat.S_IFDIR)):
                raise ValueError("В ZIP есть ссылка или специальный файл")
            if entry.flag_bits & 1 or entry.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
                raise ValueError("Неподдерживаемый формат ZIP")
            if entry.file_size > MAX_FILE:
                raise ValueError("Слишком большой файл ZIP")
            dest = out.joinpath(*name.split("/"))
            if entry.is_dir():
                dest.mkdir(parents=True, exist_ok=True)
                continue
            dest.parent.mkdir(parents=True, exist_ok=True)
            size = 0
            with z.open(entry) as src, dest.open("xb") as dst:
                while chunk := src.read(65536):
                    size += len(chunk)
                    total += len(chunk)
                    if size > MAX_FILE or total > MAX_TOTAL:
                        raise ValueError("Превышен размер распакованного ZIP")
                    dst.write(chunk)
            if size != entry.file_size:
                raise ValueError("Размер файла ZIP не совпадает")


@contextlib.contextmanager
def bound(workspace: Path, trusted: Path):
    """Старые CLI-проверки используют ROOT; вызовы оболочки сериализуются LOCK."""
    from .. import common, claims, facts, schema
    saved = [(m, getattr(m, "ROOT", None)) for m in (common, claims, facts, schema)]
    old_items = common.ITEMS_DIR
    try:
        for m, _ in saved:
            m.ROOT = trusted if m is schema else workspace
        common.ITEMS_DIR = workspace / "content/items"
        schema._cache.clear()
        yield
    finally:
        for m, value in saved:
            m.ROOT = value
        common.ITEMS_DIR = old_items
        schema._cache.clear()


class Studio:
    def __init__(self, root: str | Path, trusted: str | Path):
        self.root = Path(root)
        self.trusted = Path(trusted)
        self.workspace = self.root / "workspace"
        self.releases = self.root / "releases"
        self.exports = self.root / "exports"
        self.state = self.root / "private/state.json"
        for p in (self.releases, self.exports, self.state.parent):
            p.mkdir(parents=True, exist_ok=True)

    def bootstrap(self, archive: str) -> dict:
        if not (self.workspace / "data/website/site.yaml").is_file():
            if self.workspace.exists() and any(self.workspace.iterdir()):
                raise ValueError("Рабочая папка уже содержит файлы; импортируйте полный проект, не перезаписывая их")
            target = self.root / ("bootstrap-" + uuid.uuid4().hex)
            try:
                extract(Path(archive), target)
                if not (target / "data/website/site.yaml").is_file():
                    raise ValueError("В проекте отсутствует настройка сайта")
                if self.workspace.exists():
                    self.workspace.rmdir()
                target.rename(self.workspace)
                write_json(self.root / "private/original-files.json", manifest(self.workspace))
            finally:
                shutil.rmtree(target, ignore_errors=True)
        return self.status()

    def release(self, key: str) -> Path:
        if not ID.fullmatch(key):
            raise ValueError("Некорректный номер сборки")
        p = self.releases / key
        if not (p / "release.json").is_file():
            raise ValueError("Сборка не найдена")
        return p

    def status(self) -> dict:
        state = json.loads(self.state.read_text()) if self.state.exists() else {}
        releases = []
        for p in self.releases.glob("*/release.json"):
            if ID.fullmatch(p.parent.name):
                releases.append(json.loads(p.read_text()))
        return {"needs_recovery": (self.root / "private/sftp-journal.properties").exists(), "ready": (self.workspace / "data/website/site.yaml").is_file(),
                "last_release": state.get("last_release"), "last_published_at": state.get("last_published_at"),
                "releases": sorted(releases, key=lambda r: r.get("created_at", ""), reverse=True)}

    def materials(self) -> list:
        from ..core.repo import Repo
        from ..core.content import load_items, approval_state, stale_reasons, resolved_body
        repo = Repo(self.workspace)
        result = []
        for item in load_items(repo):
            result.append({"id": item.id, "title": item.data.get("title") or item.id, "category": item.category,
                           "variants": [{"id": v.id, "platform": v.platform, "lang": v.lang,
                                         "title": v.doc.meta.get("title", item.id),
                                         "text": resolved_body(v, repo.canonical_base()).text, "approval": approval_state(v),
                                         "stale": stale_reasons(v)} for v in item.variants().values()]})
        return result

    def facts(self) -> list:
        from ..core.repo import Repo
        from ..facts import expired
        result = []
        for f in Repo(self.workspace).facts().values():
            result.append({**f, "expired": expired(f)})
        return result

    def check(self, item_id: str | None = None) -> dict:
        from ..core.repo import Repo
        from ..core.content import load_items
        from ..core.validator import validate_canon, validate_variant
        from ..schema import errors as schema_errors
        repo = Repo(self.workspace)
        out = []
        items = load_items(repo)
        if item_id and not any(i.id == item_id for i in items):
            raise ValueError("Материал не найден")
        for item in items:
            if item_id and item.id != item_id:
                continue
            for message in schema_errors(item.data, "content_item"):
                out.append({"level": "error", "message": item.id + ": " + message})
        # Та же проверка истории/хэшей канона, что у CLI; отдельная слабая проверка не нужна.
        from ..platform_checks import canonical_check
        canonical = canonical_check(repo, item_id=item_id)
        out.extend({"level": "error", "message": message} for message in canonical.errors)
        out.extend({"level": "warn", "message": message} for message in canonical.warnings)
        for fact in repo.facts().values():
            if fact.get("class") == "FACT" and not fact.get("evidence"):
                out.append({"level": "error", "message": fact["id"] + ": факт без источника"})
        return {"findings": out, "errors": sum(x["level"] == "error" for x in out),
                "warnings": sum(x["level"] == "warn" for x in out)}

    def build(self, mode: str = "staging", review: dict | None = None) -> dict:
        from ..core.repo import Repo
        from ..core.content import load_items, approval_state, variant_sha
        from ..site.build import build
        if mode not in ("staging", "production"):
            raise ValueError("Неизвестный режим сборки")
        key = uuid.uuid4().hex
        pending = self.root / ("pending-" + key)
        source = pending / "source"
        try:
            source.mkdir(parents=True)
            copy_source(self.workspace, source)
            with bound(source, self.trusted):
                # В production проходят только одобренные варианты; draft остаётся в предпросмотре.
                repo = Repo(source)
                include = tuple((i.id, v.id) for i in load_items(repo) for v in i.variants().values()
                                if v.platform == "website" and approval_state(v) == "valid")
                findings = self._check_at(source)
                result = build(repo, mode, pending / "site", include=include if mode == "production" else (), drafts=mode == "staging")
                review_path = None
                if review is not None:
                    entry = next((e for e in result.entries if e.item.id == review["item"] and e.variant.id == review["variant"]), None)
                    if entry is None or result.pages.count(entry.path) != 1:
                        raise ValueError("У этого варианта нет страницы в локальной сборке")
                    if sum(e.path == entry.path for e in result.entries) != 1:
                        raise ValueError("На этот адрес в локальной сборке претендует несколько материалов")
                    if variant_sha(entry.variant) != review.get("sha"):
                        raise ValueError("Материал изменился после просмотра. Откройте актуальную версию")
                    review_path = entry.path
            from ..mark.release import objects
            info = {"objects": objects(result.entries), "schema": "mobile-release/v1", "id": key, "created_at": now(), "mode": mode,
                    "source": fingerprint(manifest(source)), "files": manifest(pending / "site"),
                    "pages": len(result.pages), "errors": result.errors,
                    "validation": findings, "published_at": None}
            write_json(pending / "release.json", info)
            pending.rename(self.releases / key)
            return {**info, "review_path": review_path} if review_path else info
        finally:
            shutil.rmtree(pending, ignore_errors=True)

    def _check_at(self, source: Path) -> dict:
        old = self.workspace
        try:
            self.workspace = source
            return self.check()
        finally:
            self.workspace = old

    def export(self, key: str | None = None, termux: bool = False) -> dict:
        if key is None:
            key = self.status().get("last_release")
            if not key:
                raise ValueError("Опубликованный сайт ещё не сохранён на устройстве")
        release = self.release(key)
        target = self.exports / (("termux-" if termux else "site-") + key + ".zip")
        temp = target.with_suffix(".part")
        try:
            with zipfile.ZipFile(temp, "w", compression=zipfile.ZIP_DEFLATED) as z:
                for p in files(release):
                    check_secret_bytes(p.read_bytes())
                    z.write(p, p.relative_to(release).as_posix())
                if termux:
                    runtime = self.trusted / "termux-runtime.zip"
                    if not runtime.is_file():
                        raise ValueError("Переустановите приложение: runtime Termux отсутствует")
                    z.write(runtime, "runtime.zip")
                    z.writestr("run-termux.py", "from pathlib import Path\nimport sys, zipfile\nr=Path(__file__).resolve().parent\nwith zipfile.ZipFile(r/'runtime.zip') as z: z.extractall(r/'runtime')\nsys.path.insert(0,str(r/'runtime'))\nfrom tools.cs.mobile.termux import main\nmain(r)\n")
                    z.writestr("collect-termux.py", "from pathlib import Path\nimport sys, zipfile\nr=Path(__file__).resolve().parent\nwith zipfile.ZipFile(r/'runtime.zip') as z: z.extractall(r/'runtime')\nsys.path.insert(0,str(r/'runtime'))\nfrom tools.cs.mobile.termux import collect_workflow\ncollect_workflow(r)\n")
                    z.writestr("TERMUX.txt", "Один раз: pkg install python python-numpy python-pillow git\npip install PyYAML==6.0.3 jsonschema==4.17.3 pyrsistent==0.20.0 attrs==26.1.0\nДля полного анализа истории: python collect-termux.py (нужны ваши полные Git-клоны).\nРаспакуйте весь пакет в домашнюю папку Termux; python run-termux.py\nИспользуется существующий ключ ~/.config/dpsmpx/mark.key. Ключ не включается в пакет.\nИмпортируйте marked-*.zip в приложение. Этот шаг не выкладывает сайт.\n")
                z.writestr("package.json", json.dumps({"schema": "mobile-package/v1", "release": key,
                                                        "files": manifest(release)}, ensure_ascii=False))
            os.replace(temp, target)
        finally:
            temp.unlink(missing_ok=True)
        return {"file": str(target), "name": target.name, "sha256": digest(target), "size": target.stat().st_size}

    def import_package(self, archive: str) -> dict:
        pending = self.root / ("import-" + uuid.uuid4().hex)
        old = self.root / ("previous-workspace-" + uuid.uuid4().hex)
        try:
            extract(Path(archive), pending)
            source = pending / "source"
            if not (source / "data/website/site.yaml").is_file():
                raise ValueError("Нужен полный пакет с исходной папкой source, не отдельная страница")
            for p in source.iterdir():
                if p.name not in SOURCE_DIRS:
                    raise ValueError("Неизвестная папка исходного пакета: " + p.name)
            for p in files(source):
                check_secret_bytes(p.read_bytes())
            # Неизвестная схема отклоняется до замены рабочей копии; ошибки фактов видны после импорта.
            from ..schema import errors as schema_errors
            cfg = yaml.safe_load((source / "data/website/site.yaml").read_text())
            errors = schema_errors(cfg, "site")
            if errors:
                raise ValueError("Настройка сайта не прошла проверку: " + "; ".join(errors[:3]))
            had_previous = self.workspace.exists()
            if had_previous:
                self.workspace.rename(old)
            try:
                source.rename(self.workspace)
            except BaseException:
                if had_previous:
                    old.rename(self.workspace)
                raise
            if had_previous:
                backup = self.root / "backups" / old.name
                backup.parent.mkdir(parents=True, exist_ok=True)
                old.rename(backup)
            return {"imported": True, "status": self.status()}
        finally:
            shutil.rmtree(pending, ignore_errors=True)

    def confirm_release(self, key: str, proof: dict) -> dict:
        p = self.release(key)
        info = json.loads((p / "release.json").read_text())
        if info["mode"] != "production" or info["errors"] or info["validation"]["errors"]:
            raise ValueError("Эта сборка не разрешена для публикации")
        if manifest(p / "site") != info["files"] or proof.get("files") != info["files"]:
            raise ValueError("Файлы выпуска или подтверждение хостинга не совпадают")
        if (info.get("receipt") or {}).get("files") != info["files"] or not info.get("marked"):
            raise ValueError("Перед публикацией нужна проверенная метка сборки")
        info["published_at"] = now()
        # Публичный реестр происхождения сохраняется в рабочей копии и пойдёт в GitHub.
        receipt = info["receipt"]
        record = {"schema": "site-release/v1", "id": "mobile-" + key,
                  "site": "production", "commit": None, "key_id": receipt["key_id"],
                  "methods": sorted({f["method"] for f in receipt["records"] if f.get("method")}), "files": receipt["records"]}
        from ..mark.release import manifest_bytes
        path = self.workspace / "data/provenance/site-releases" / record["id"] / "manifest.json"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(manifest_bytes(record))
        write_json(p / "release.json", info)
        write_json(self.state, {"last_release": key, "last_published_at": info["published_at"]})
        return info

    def preview_info(self, key: str) -> dict:
        p = self.release(key)
        cfg = p / "source/data/website/site.yaml"
        data = yaml.safe_load(cfg.read_text()) if cfg.is_file() else {}
        aliases = [data.get("canonical_base", "")] + [v.get("base_url", "") for v in data.get("environments", {}).values()]
        return {"site": str(p / "site"), "aliases": aliases}

    def adopt_download(self, folder: str, proof: dict) -> dict:
        """Сверенная SFTP-копия, без выдуманной даты её прошлой публикации."""
        path = Path(folder).resolve()
        if path.parent != (self.root / "private").resolve() or not path.name.startswith("download-"):
            raise ValueError("Неверная папка скачивания")
        values = manifest(path)
        if not values or values != proof or "index.html" not in values:
            raise ValueError("Копия хостинга неполная")
        for p in files(path):
            check_secret_bytes(p.read_bytes())
        index = (path / "index.html").read_text(errors="replace").lower()
        if "домен не прилинкован" in index or "beget.com/parking" in index:
            raise ValueError("На хостинге заглушка; последний выпуск не изменён")
        state = json.loads(self.state.read_text()) if self.state.exists() else {}
        previous = state.get("last_release") or ""
        if ID.fullmatch(previous):
            saved = self.releases / previous
            metadata = saved / "release.json"
            if metadata.is_file() and (saved / "site").is_dir():
                info = json.loads(metadata.read_text())
                if info.get("files") == values == manifest(saved / "site"):
                    return info
        key = uuid.uuid4().hex
        pending = self.root / ("pending-" + key)
        try:
            pending.mkdir()
            copy_source(self.workspace, pending / "source")
            shutil.copytree(path, pending / "site")
            if manifest(pending / "site") != values:
                raise ValueError("Копия изменилась во время сохранения")
            info = {"schema": "mobile-release/v1", "id": key, "created_at": now(), "mode": "downloaded",
                    "source_matched": False, "files": values, "pages": sum(n.endswith(".html") for n in values),
                    "errors": [], "validation": {"errors": 0, "warnings": 0}, "published_at": None, "downloaded_at": now()}
            write_json(pending / "release.json", info)
            pending.rename(self.releases / key)
            write_json(self.state, {"last_release": key, "last_published_at": None, "downloaded_at": info["downloaded_at"]})
            return info
        finally:
            shutil.rmtree(pending, ignore_errors=True)

    def call(self, command: str, data: dict | None = None):
        data = data or {}
        with LOCK, bound(self.workspace, self.trusted):
            if command.startswith("editor_"):
                from .editor import Editor
                return Editor(self).action(command, data)
            if command in {"post_detail", "prepare_variant", "approve_variant", "export_post", "record_manual", "reconcile_post", "publications"}:
                from .publications import action
                return action(self, command, data)
            if command == "status": return self.status()
            if command == "bootstrap": return self.bootstrap(data["archive"])
            if command == "materials": return self.materials()
            if command == "facts": return self.facts()
            if command == "check": return self.check(data.get("item"))
            if command == "build": return self.build(data.get("mode", "staging"))
            if command == "review_variant": return self.build(review=data)
            if command == "export": return self.export(data.get("id"), data.get("termux", False))
            if command == "import": return self.import_package(data["archive"])
            if command == "confirm_release": return self.confirm_release(data["id"], data["proof"])
            if command == "preview_info": return self.preview_info(data["id"])
            if command == "live_site":
                from .beget import public_report
                return public_report()
            if command == "adopt_download": return self.adopt_download(data["folder"], data["proof"])
            if command == "sources":
                p = self.root / "private/repository-observations.json"
                return json.loads(p.read_text()) if p.exists() else {"repositories": []}
            if command in {"sync_preview", "sync_pull", "sync_push", "collect_sources"}:
                raise ValueError("Эта операция требует разблокированной службы")
            raise ValueError("Неизвестная операция")


def invoke(root: str, trusted: str, command: str, payload: str = "{}") -> str:
    result = Studio(root, trusted).call(command, json.loads(payload))
    return json.dumps(result, ensure_ascii=False, default=str)


def connected(root: str, trusted: str, command: str, payload: str, access: str, lifetime=None) -> str:
    """Доступ передаётся только из RAM службы, не сериализуется в рабочие файлы."""
    from .github import GitHub, Sync, collect
    studio, data, profile = Studio(root, trusted), json.loads(payload), json.loads(access)
    with LOCK, bound(studio.workspace, studio.trusted):
        if command == "beget_report":
            from .beget import report
            return json.dumps(report(profile), ensure_ascii=False)
        if command in {"site_inbox", "site_report", "site_probe"}:
            from ..core.repo import Repo
            from .site_access import read
            operation = "access" if command == "site_probe" else command.removeprefix("site_")
            result = read(Repo(studio.workspace).canonical_base(), profile, operation, data)
            return json.dumps(result, ensure_ascii=False)
        if command in {"import_marked", "publish_candidate"}:
            from .release import action
            result = action(studio, command, data, profile)
            return json.dumps(result, ensure_ascii=False, default=str)
        if command in {"publish_post", "post_detail"}:
            from .publications import action
            result = action(studio, command, data, profile, lifetime)
            return json.dumps(result, ensure_ascii=False, default=str)
        github = profile.get("github") or {}
        api = GitHub(github.get("token", ""), lifetime=lifetime)
        if command == "collect_sources":
            result = collect(studio, api)
        else:
            sync = Sync(studio, api, github.get("repository", ""))
            if command == "sync_preview": result = sync.preview()
            elif command == "sync_pull": result = sync.pull(data["id"])
            elif command == "sync_push": result = sync.push(data["id"])
            else: raise ValueError("Неизвестная подключённая операция")
    return json.dumps(result, ensure_ascii=False, default=str)
