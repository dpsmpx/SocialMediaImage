"""GitHub REST: проверяемые срезы и черновики, без токенов в файлах (Д56)."""
from __future__ import annotations

import base64
import hashlib
import json
import re
import shutil
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path

from .engine import SOURCE_DIRS, MAX_FILE, MAX_TOTAL, files, fingerprint, manifest, now, public_path, write_json, copy_source

SLUG = re.compile(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
SHA = re.compile(r"[0-9a-f]{40}")


def blob_sha(raw: bytes) -> str:
    return hashlib.sha1(b"blob " + str(len(raw)).encode() + b"\0" + raw).hexdigest()


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        # Authorization никогда не отправляется перенаправленному серверу.
        raise ValueError("GitHub перенаправил запрос; проверьте актуальное имя репозитория")


class GitHub:
    def __init__(self, token: str, lifetime=None):
        if not token or any(c in token for c in "\r\n"):
            raise ValueError("Подключите GitHub")
        self._token = token
        self._lifetime = lifetime
        self._opener = urllib.request.build_opener(NoRedirect())

    def request(self, method: str, path: str, data=None):
        if self._lifetime is not None and not self._lifetime.get():
            raise ValueError("Служба остановлена; войдите снова")
        if not path.startswith("/") or ".." in path.split("/"):
            raise ValueError("Недопустимый путь API")
        body = None if data is None else json.dumps(data).encode()
        req = urllib.request.Request("https://api.github.com" + path, data=body, method=method,
            headers={"Authorization": "Bearer " + self._token, "Accept": "application/vnd.github+json",
                     "X-GitHub-Api-Version": "2022-11-28", "User-Agent": "SocialMediaImage-Android",
                     "Content-Type": "application/json"})
        try:
            with self._opener.open(req, timeout=40) as response:
                raw = response.read(MAX_FILE + 1)
                if len(raw) > MAX_FILE:
                    raise ValueError("Ответ GitHub слишком большой")
                if self._lifetime is not None and not self._lifetime.get():
                    raise ValueError("Служба остановлена; результат операции проверьте на GitHub")
                return json.loads(raw) if raw else {}
        except urllib.error.HTTPError as e:
            reasons = {401: "войдите снова", 403: "нет права доступа или исчерпан лимит API", 404: "репозиторий или ветка недоступны", 409: "изменения конфликтуют", 422: "GitHub отклонил изменение"}
            raise ValueError(f"GitHub HTTP {e.code}: {reasons.get(e.code, 'повторите позже')}") from None
        except (urllib.error.URLError, TimeoutError):
            raise ValueError("GitHub недоступен; локальные файлы сохранены") from None

    @staticmethod
    def prefix(slug: str) -> str:
        if not SLUG.fullmatch(slug) or any(p in {".", ".."} for p in slug.split("/")):
            raise ValueError("Укажите репозиторий в формате владелец/имя")
        return "/repos/" + slug

    def snapshot(self, slug: str, branch: str | None = None) -> dict:
        prefix = self.prefix(slug)
        meta = self.request("GET", prefix)
        branch = branch or meta["default_branch"]
        commit = self.request("GET", prefix + "/commits/" + urllib.parse.quote(branch, safe=""))
        head = commit["sha"]
        tree_id = commit["commit"]["tree"]["sha"]
        tree = self.request("GET", prefix + "/git/trees/" + tree_id + "?recursive=1")
        if tree.get("truncated"):
            raise ValueError("GitHub вернул неполное дерево; используйте Termux с полным клоном")
        result = {}
        for entry in tree["tree"]:
            name = entry["path"]
            if name.split("/", 1)[0] not in SOURCE_DIRS or not public_path(name):
                continue
            if entry["type"] != "blob" or entry.get("mode") == "120000":
                if entry.get("mode") == "120000":
                    raise ValueError("Рабочее дерево содержит символическую ссылку")
                continue
            if entry.get("size", 0) > MAX_FILE:
                raise ValueError("В репозитории слишком большой файл")
            result[name] = entry["sha"]
        if "data/website/site.yaml" not in result:
            raise ValueError("В репозитории нет проекта SocialMediaImage")
        return {"repository": slug, "branch": branch, "head": head, "tree": tree_id, "files": result, "checked_at": now()}

    def blob(self, slug: str, sha: str) -> bytes:
        if not SHA.fullmatch(sha):
            raise ValueError("Некорректный SHA GitHub")
        value = self.request("GET", self.prefix(slug) + "/git/blobs/" + sha)
        if value.get("encoding") != "base64":
            raise ValueError("Неизвестная кодировка GitHub")
        raw = base64.b64decode(value["content"])
        if len(raw) > MAX_FILE or blob_sha(raw) != sha:
            raise ValueError("Содержимое GitHub не совпадает с SHA")
        return raw


class Sync:
    def __init__(self, studio, api: GitHub, slug: str):
        self.studio, self.api, self.slug = studio, api, slug
        api.prefix(slug)
        self.state = studio.root / "private/github-base.json"
        self.plan = studio.root / "private/github-plan.json"

    def local(self):
        return {p.relative_to(self.studio.workspace).as_posix(): blob_sha(p.read_bytes()) for p in files(self.studio.workspace)
                if p.relative_to(self.studio.workspace).parts[0] in SOURCE_DIRS}

    def preview(self) -> dict:
        remote = self.api.snapshot(self.slug)
        local = self.local()
        base = json.loads(self.state.read_text()) if self.state.exists() else {}
        if base.get("repository") != self.slug:
            base = {}
        previous = base.get("files", {})
        changes = []
        for name in sorted(set(local) | set(remote["files"]) | set(previous)):
            l, r, b = local.get(name), remote["files"].get(name), previous.get(name)
            if l == r:
                continue
            # При первом подключении ни одна отличающаяся локальная копия не затирается.
            kind = "conflict" if l != b and r != b else "local" if l != b else "remote"
            changes.append({"path": name, "kind": kind, "deleted_remote": r is None})
        data = {"remote": remote, "local": local, "changes": changes, "id": uuid.uuid4().hex}
        write_json(self.plan, data)
        return {"id": data["id"], "head": remote["head"], "changes": changes,
                "conflicts": sum(c["kind"] == "conflict" for c in changes), "first_connection": not bool(base)}

    def _plan(self, plan_id: str) -> dict:
        value = json.loads(self.plan.read_text()) if self.plan.exists() else {}
        if value.get("id") != plan_id or value.get("remote", {}).get("repository") != self.slug:
            raise ValueError("Повторите сравнение с GitHub")
        if value["local"] != self.local():
            raise ValueError("Локальные файлы изменились; повторите сравнение")
        current = self.api.snapshot(self.slug)
        if current["head"] != value["remote"]["head"]:
            raise ValueError("GitHub изменился; повторите сравнение")
        return value

    def pull(self, plan_id: str) -> dict:
        value = self._plan(plan_id)
        # Сначала скачиваем всё, потом меняем рабочее дерево. Конфликт сохраняет обе версии.
        pending = self.studio.root / ("github-pull-" + uuid.uuid4().hex)
        backup = self.studio.root / "backups" / ("github-" + uuid.uuid4().hex)
        pending.mkdir()
        merged = self.studio.root / ("github-merged-" + uuid.uuid4().hex)
        replaced = False
        try:
            total = 0
            for name, sha in value["remote"]["files"].items():
                raw = self.api.blob(self.slug, sha)
                from .engine import check_secret_bytes
                check_secret_bytes(raw)
                total += len(raw)
                if total > MAX_TOTAL:
                    raise ValueError("Проект слишком большой")
                p = pending / name
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_bytes(raw)
            # Схемы APK проверяют конфигурацию до замены файлов.
            from ..schema import errors
            import yaml
            problems = errors(yaml.safe_load((pending / "data/website/site.yaml").read_text()), "site")
            if problems:
                raise ValueError("Настройка сайта GitHub не прошла проверку")
            if value["local"] != self.local():
                raise ValueError("Файлы изменились во время скачивания")
            copy_source(self.studio.workspace, merged)
            for change in value["changes"]:
                if change["kind"] == "local":
                    continue
                name = change["path"]
                source, dest = pending / name, merged / name
                if change["kind"] == "conflict":
                    if source.exists():
                        dest = merged / "data/sync-conflicts" / value["id"] / name
                    else:
                        write_json(merged / "data/sync-conflicts" / value["id"] / (name + ".deleted.json"), {"deleted_on_github": name})
                        continue
                if source.is_file():
                    dest.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copyfile(source, dest)
                else:
                    dest.unlink(missing_ok=True)
            if value["local"] != self.local():
                raise ValueError("Файлы изменились во время подготовки; рабочая копия сохранена")
            backup.mkdir(parents=True)
            self.studio.workspace.rename(backup / "local")
            replaced = True
            try:
                merged.rename(self.studio.workspace)
            except BaseException:
                (backup / "local").rename(self.studio.workspace)
                replaced = False
                raise
            write_json(self.state, value["remote"])
            self.plan.unlink(missing_ok=True)
            return {"conflicts": sum(c["kind"] == "conflict" for c in value["changes"]), "backup": backup.name}
        except BaseException:
            # В случае ошибки записи возвращается полная прежняя копия, а не смесь версий.
            if replaced and (backup / "local").exists():
                shutil.rmtree(self.studio.workspace)
                (backup / "local").rename(self.studio.workspace)
            raise
        finally:
            shutil.rmtree(pending, ignore_errors=True)
            shutil.rmtree(merged, ignore_errors=True)

    def push(self, plan_id: str) -> dict:
        value = self._plan(plan_id)
        if any(c["kind"] in {"conflict", "remote"} for c in value["changes"]):
            raise ValueError("Сначала получите изменения GitHub и разберите конфликты")
        if (self.studio.workspace / "data/sync-conflicts").exists() and any(p.is_file() for p in (self.studio.workspace / "data/sync-conflicts").rglob("*")):
            raise ValueError("Разберите сохранённые конфликты перед отправкой")
        checks = self.studio.check()
        if checks["errors"]:
            raise ValueError("Исправьте ошибки проверки материалов до отправки")
        prefix = self.api.prefix(self.slug)
        entries = []
        for change in value["changes"]:
            name = change["path"]
            path = self.studio.workspace / name
            sha = None
            if path.exists():
                raw = path.read_bytes()
                from .engine import check_secret_bytes
                check_secret_bytes(raw, name)
                response = self.api.request("POST", prefix + "/git/blobs", {"encoding": "base64", "content": base64.b64encode(raw).decode()})
                sha = response["sha"]
                if sha != blob_sha(raw):
                    raise ValueError("GitHub вернул другой SHA файла")
            entries.append({"path": name, "mode": "100644", "type": "blob", "sha": sha})
        if not entries:
            raise ValueError("Изменений для отправки нет")
        if value["local"] != self.local():
            raise ValueError("Файлы изменились во время отправки; основная ветка не менялась")
        tree = self.api.request("POST", prefix + "/git/trees", {"base_tree": value["remote"]["tree"], "tree": entries})
        commit = self.api.request("POST", prefix + "/git/commits", {"message": "Материалы мобильной студии", "tree": tree["sha"], "parents": [value["remote"]["head"]]})
        branch = "mobile/draft-" + uuid.uuid4().hex[:16]
        self.api.request("POST", prefix + "/git/refs", {"ref": "refs/heads/" + branch, "sha": commit["sha"]})
        pr = self.api.request("POST", prefix + "/pulls", {"title": "Материалы мобильной студии", "head": branch,
            "base": value["remote"]["branch"], "draft": True, "body": "Локальные материалы проверены. Перед main требуется просмотр и подтверждение автора."})
        result = {"number": pr["number"], "url": pr["html_url"], "head": commit["sha"], "source": fingerprint(manifest(self.studio.workspace))}
        write_json(self.studio.root / "private/github-draft.json", result)
        return result


def collect(studio, api: GitHub) -> list:
    """Наблюдения API отделены от FACT: данные репозиториев не одобряются автоматически."""
    import yaml
    scope = yaml.safe_load((studio.workspace / "data/progress/scope.yaml").read_text())
    result = []
    for repo in scope.get("repos", []):
        slug = repo["slug"]
        prefix = api.prefix(slug)
        row = {"key": repo["key"], "checked_at": now(), "source": "https://github.com/" + slug}
        try:
            meta = api.request("GET", prefix)
            branch = meta["default_branch"]
            commit = api.request("GET", prefix + "/commits/" + urllib.parse.quote(branch, safe=""))
            row.update({"access": "available", "head": commit["sha"], "updated_at": meta["pushed_at"],
                        "private": meta["private"], "archived": meta["archived"], "kind": "observed",
                        "evidence": "https://github.com/" + slug + "/commit/" + commit["sha"]})
            # В этом наборе нет закрытого кода, документов, имён веток и текста коммитов.
        except ValueError:
            row.update({"access": "limited", "kind": "unknown"})
        result.append(row)
    write_json(studio.root / "private/repository-observations.json", {"checked_at": now(), "repositories": result})
    return result
